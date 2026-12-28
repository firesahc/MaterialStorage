#include <algorithm>
#include <cerrno>
#include <cstdio>
#include <cstring>
#include <fcntl.h>
#include <ios>
#include <jni.h>
#include <mutex>
#include <poll.h>
#include <sys/socket.h>
#include <sys/syscall.h>
#include <sys/wait.h>
#include <time.h>
#include <sstream>
#include <string>
#include <sys/stat.h>
#include <sys/mount.h>
#include <unistd.h>

#include "android-base/stringprintf.h"
#include "android-base/unique_fd.h"
#include "android_filesystem_config.h"
#include "fuse_policy.h"
#include "linux_syscall_support.h"
#include "logging.h"
#include "misc.h"
#include "obfs-string.h"
#include "include/mount_transaction_policy.h"
#include "Mount.h"

using android::base::StringPrintf;

/// 挂载事务阶段：语义对齐 mount_transaction::Phase，
/// BASELINE_READY 仍处于异步卸载窗口，超时按污染处理。
enum class MountPhase : int {
    PREPARE = static_cast<int>(mount_transaction::Phase::PREPARE),
    NAMESPACE_ENTERED = static_cast<int>(mount_transaction::Phase::NAMESPACE_ENTERED),
    MUTATING_BASELINE = static_cast<int>(mount_transaction::Phase::MUTATING_BASELINE),
    BASELINE_READY = static_cast<int>(mount_transaction::Phase::BASELINE_READY),
    APPLYING_RULES = static_cast<int>(mount_transaction::Phase::APPLYING_RULES),
    ROLLING_BACK = static_cast<int>(mount_transaction::Phase::ROLLING_BACK),
    /// RESULT 消息专用终态标注；非 mount_transaction 阶段，恒为安全态。
    COMPLETED = 6,
    UNKNOWN = -1,
};

static const char *mount_phase_name(MountPhase phase) {
    switch (phase) {
        case MountPhase::PREPARE:
            return "prepare";
        case MountPhase::NAMESPACE_ENTERED:
            return "namespace_entered";
        case MountPhase::MUTATING_BASELINE:
            return "mutating_baseline";
        case MountPhase::BASELINE_READY:
            return "baseline_ready";
        case MountPhase::APPLYING_RULES:
            return "applying_rules";
        case MountPhase::ROLLING_BACK:
            return "rolling_back";
        case MountPhase::COMPLETED:
            return "completed";
        default:
            return "unknown";
    }
}

constexpr bool phase_may_have_dirty_namespace(MountPhase phase) {
    return phase != MountPhase::COMPLETED && phase != MountPhase::UNKNOWN &&
            mount_transaction::phase_may_have_dirty_namespace(
                    static_cast<mount_transaction::Phase>(phase));
}

/// socket 消息类型：RESULT 为终态消息（恰好一条），PROGRESS 为过程消息（零或多条）。
enum class MountMessageType : int {
    RESULT = 0,
    PROGRESS = 1,
};

/// MountStatus 的 socket wire 协议版本：父子进程同 APK 编译部署，仅防混版兜底。
constexpr int kMountStatusSchemaVersion = 3;

struct MountStatus {
    int schema_version;
    int message_type;
    int phase;
    int ok;
    int err;
    int index;
    int namespace_dirty;
    int target_terminated;
    int elapsed_ms;
    int child_signal;
    int child_exit;
    int disposition_errno;
    char disposition[32];
    char stage[32];
    char source[PATH_MAX];
    char target[PATH_MAX];
};

static void copy_status_value(char *destination, size_t size, const char *value) {
    if (size == 0) return;
    if (value == nullptr) {
        destination[0] = '\0';
        return;
    }
    snprintf(destination, size, "%s", value);
}

static MountStatus make_mount_status(int ok, const char *stage, int err = 0, int index = -1,
                                     const char *source = nullptr, const char *target = nullptr,
                                     MountPhase phase = MountPhase::UNKNOWN,
                                     bool namespace_dirty = false,
                                     bool target_terminated = false) {
    MountStatus status{};
    status.schema_version = kMountStatusSchemaVersion;
    status.message_type = static_cast<int>(MountMessageType::RESULT);
    status.phase = static_cast<int>(phase);
    status.child_exit = -1;
    status.ok = ok;
    status.err = err;
    status.index = index;
    status.namespace_dirty = namespace_dirty ? 1 : 0;
    status.target_terminated = target_terminated ? 1 : 0;
    copy_status_value(status.stage, sizeof(status.stage), stage);
    copy_status_value(status.source, sizeof(status.source), source);
    copy_status_value(status.target, sizeof(status.target), target);
    return status;
}

// SOCK_SEQPACKET 每包仅含一条消息。首个变更须经父进程确认，
// 避免在进度尚处队列而父端已超时的窗口内开始修改目标 namespace。
static bool write_mount_status(int fd, const MountStatus &status) {
    return TEMP_FAILURE_RETRY(send(fd, &status, sizeof(status), MSG_NOSIGNAL)) == sizeof(status);
}

static void write_mount_progress(int fd, MountPhase phase, int index = -1) {
    MountStatus progress{};
    progress.schema_version = kMountStatusSchemaVersion;
    progress.message_type = static_cast<int>(MountMessageType::PROGRESS);
    progress.phase = static_cast<int>(phase);
    progress.index = index;
    if (!write_mount_status(fd, progress)) sys__exit(2);
    if (phase == MountPhase::MUTATING_BASELINE) {
        char ack;
        if (TEMP_FAILURE_RETRY(recv(fd, &ack, 1, 0)) != 1 || ack != 1) sys__exit(2);
    }
}

// 调试标记与阶段协议正交。丢失标记不影响事务，不触发 ACK，也不刷新阶段预算。
enum class ChildStep : unsigned {
    Identity, MountInfo, Baseline, Recovery, Overlay, Rules, Rollback, Result, Count
};
#ifndef NDEBUG
struct StepPacket { unsigned magic; ChildStep step; };
constexpr unsigned kStepMagic = 0x4d435354;
static void mark_step(int sock, ChildStep step) {
    const int saved = errno;
    const StepPacket packet{kStepMagic, step};
    send(sock, &packet, sizeof(packet), MSG_NOSIGNAL | MSG_DONTWAIT);
    errno = saved;
}
#else
static void mark_step(int, ChildStep) {}
#endif

static std::string json_escape(const char *value) {
    std::ostringstream out;
    if (value == nullptr) {
        return "";
    }
    for (const char *p = value; *p; ++p) {
        switch (*p) {
            case '\\':
                out << "\\\\";
                break;
            case '"':
                out << "\\\"";
                break;
            case '\n':
                out << "\\n";
                break;
            case '\r':
                out << "\\r";
                break;
            case '\t':
                out << "\\t";
                break;
            default:
                out << *p;
        }
    }
    return out.str();
}

static std::string mount_status_to_json(const MountStatus &status, int pid, int uid) {
    std::ostringstream out;
    out << "{\"schemaVersion\":" << status.schema_version
        << ",\"messageType\":" << status.message_type
        << ",\"success\":" << (status.ok == 0 ? "true" : "false")
        << ",\"stage\":\"" << json_escape(status.stage) << "\""
        << ",\"phase\":" << status.phase
        << ",\"phaseName\":\"" << mount_phase_name(static_cast<MountPhase>(status.phase)) << "\"";
    out << ",\"elapsedMs\":" << status.elapsed_ms
        << ",\"childSignal\":" << status.child_signal
        << ",\"childExit\":" << status.child_exit
        << ",\"targetDisposition\":\"" << status.disposition << "\""
        << ",\"dispositionErrno\":" << status.disposition_errno;
    out << ",\"errno\":" << status.err
        << ",\"error\":\"" << json_escape(status.err == 0 ? "" : strerror(status.err)) << "\""
        << ",\"failedIndex\":" << status.index
        << ",\"namespaceDirty\":" << (status.namespace_dirty != 0 ? "true" : "false")
        << ",\"targetTerminated\":" << (status.target_terminated != 0 ? "true" : "false")
        << ",\"pid\":" << pid
        << ",\"uid\":" << uid
        << ",\"source\":\"" << json_escape(status.source) << "\""
        << ",\"target\":\"" << json_escape(status.target) << "\"}";
    return out.str();
}

static bool is_storage_path(const char *path) {
    if (path == nullptr) {
        return false;
    }
    const std::string storage = "/storage/"_iobfs.c_str();
    if (strncmp(path, storage.c_str(), storage.size()) != 0) {
        return false;
    }
    for (const char *p = path; *p != '\0'; ++p) {
        if (*p != '/') {
            continue;
        }
        if (p[1] == '/') {
            return false;
        }
        if (p[1] == '.' && (p[2] == '/' || p[2] == '\0')) {
            return false;
        }
        if (p[1] == '.' && p[2] == '.' && (p[3] == '/' || p[3] == '\0')) {
            return false;
        }
    }
    return true;
}

static void fail_child(int sock, const char *stage, int err, int index = -1,
                       const char *source = nullptr, const char *target = nullptr,
                       MountPhase phase = MountPhase::UNKNOWN,
                       bool namespace_dirty = false) {
    write_mount_status(sock, make_mount_status(-1, stage, err, index, source, target,
                                               phase, namespace_dirty));
    sys__exit(1);
}

/// zygote 等待结果：目标消失、真正超时和读取故障必须分别处理。
enum class ZygoteWaitResult {
    OK,
    GONE,
    TIMEOUT,
    ERROR,
};

static bool is_target_gone_errno(int error) {
    return error == ENOENT || error == ESRCH;
}

/// attr/current 的 ENOENT 可能只是该 proc 属性不可用；只有 PID 目录也消失才算目标退出。
static ZygoteWaitResult classify_target_path_error(int pid, int error) {
    if (!is_target_gone_errno(error)) {
        return ZygoteWaitResult::ERROR;
    }
    const std::string proc_path = StringPrintf("/proc/%d"_iobfs.c_str(), pid);
    if (access(proc_path.c_str(), F_OK) == 0) {
        return ZygoteWaitResult::ERROR;
    }
    return is_target_gone_errno(errno) ? ZygoteWaitResult::GONE
                                       : ZygoteWaitResult::ERROR;
}

struct TargetIdentityFailure {
    const char *stage;
    int error;
};

/// 只有明确身份不匹配或 /proc/<pid> 确认消失才属于目标生命周期结果；
/// stat/status 的读写、权限及解析故障必须保留为普通身份读取错误。
static TargetIdentityFailure classify_target_identity_failure(pid_t pid, int error) {
    if (error == ESTALE) {
        return {"target_identity", ESTALE};
    }
    if (is_target_gone_errno(error) &&
        classify_target_path_error(pid, error) == ZygoteWaitResult::GONE) {
        return {"target_gone", error};
    }
    return {"target_identity_error", error != 0 ? error : EIO};
}

/// 等待目标离开 zygote context。失败原因通过 out_errno 返回。
static ZygoteWaitResult wait_zygote(int pid, int *out_errno) {
    if (out_errno == nullptr) {
        return ZygoteWaitResult::ERROR;
    }
    *out_errno = 0;
    if (pid <= 0) {
        *out_errno = EINVAL;
        return ZygoteWaitResult::ERROR;
    }

    const int sleep_time_us = 5 * 1000;
    int slept_time_us = 0;
    const std::string path = StringPrintf("/proc/%d/attr/current"_iobfs.c_str(), pid);
    if (access(path.c_str(), F_OK) != 0) {
        const int error = errno;
        *out_errno = error;
        return classify_target_path_error(pid, error);
    }

    char nice_name[PATH_MAX];
    while (true) {
        const int fd = TEMP_FAILURE_RETRY(sys_open(path.c_str(), O_RDONLY | O_CLOEXEC, 0));
        if (fd < 0) {
            const int error = errno;
            *out_errno = error;
            return classify_target_path_error(pid, error);
        }

        const ssize_t read_bytes = TEMP_FAILURE_RETRY(
                sys_read(fd, nice_name, sizeof(nice_name) - 1));
        const int read_errno = errno;
        sys_close(fd);

        if (read_bytes < 0) {
            *out_errno = read_errno;
            return classify_target_path_error(pid, read_errno);
        }
        if (read_bytes == 0 || static_cast<size_t>(read_bytes) >= sizeof(nice_name)) {
            *out_errno = EIO;
            return ZygoteWaitResult::ERROR;
        }
        nice_name[read_bytes] = '\0';

        if (!strcmp("u:r:zygote:s0"_iobfs.c_str(), nice_name)) {
            TEMP_FAILURE_RETRY(usleep(sleep_time_us));
            slept_time_us += sleep_time_us;
            if (slept_time_us > 5 * 1000 * 1000) {
                *out_errno = ETIMEDOUT;
                return ZygoteWaitResult::TIMEOUT;
            }
        } else {
#ifdef DEBUG
            // LOGE("wait %d for %dms"_iobfs.c_str(), pid, slept_time_us / 1000);
#endif
            return ZygoteWaitResult::OK;
        }
    }
}

static int64_t mount_now_ms() {
    timespec now{};
    clock_gettime(CLOCK_MONOTONIC, &now);
    return now.tv_sec * 1000LL + now.tv_nsec / 1000000;
}

// 只等待本次 fork 的子进程。SIGCHLD 可能由其他线程消费，不能据此判定超时。
// waitpid 已回收或 ECHILD 后绝不再向这个数字 PID 发信号。
static void reap_mount_child(pid_t child, MountStatus &status, bool abort_child) {
    int64_t deadline = mount_now_ms() + (abort_child ? 0 : 1000);
    bool sent_kill = false;
    for (;;) {
        int code = 0;
        const pid_t result = TEMP_FAILURE_RETRY(sys_waitpid(child, &code, WNOHANG));
        if (result == child) {
            if (WIFSIGNALED(code)) status.child_signal = WTERMSIG(code);
            if (WIFEXITED(code)) status.child_exit = WEXITSTATUS(code);
            return;
        }
        if (result < 0) {
            if (errno != ECHILD) LOGE("mount waitpid failed: %d", errno);
            return;
        }
        if (mount_now_ms() >= deadline) {
            if (sent_kill) {
                LOGE("mount child %d did not exit after SIGKILL", child);
                return;
            }
            if (sys_kill(child, SIGKILL) < 0 && errno != ESRCH) {
                LOGE("mount child SIGKILL failed: %d", errno);
            }
            sent_kill = true;
            deadline = mount_now_ms() + 1000;
        }
        usleep(1000);
    }
}

// 父进程只接受明确的成功或失败。零填充、字符串未终止及相互矛盾的
// RESULT 都不能覆盖父端已经确认的变更进度。
static bool valid_child_result(const MountStatus &m, MountPhase confirmed) {
    if (!m.stage[0] || !memchr(m.stage, 0, sizeof(m.stage)) ||
        !memchr(m.source, 0, sizeof(m.source)) || !memchr(m.target, 0, sizeof(m.target)) ||
        m.target_terminated || m.disposition[0] || m.disposition_errno ||
        m.child_signal || m.child_exit != -1) return false;
    if (m.ok == 0) {
        return m.phase == static_cast<int>(MountPhase::COMPLETED) &&
               !strcmp(m.stage, "success") && !m.namespace_dirty && m.err == 0 &&
               (confirmed == MountPhase::BASELINE_READY || confirmed == MountPhase::APPLYING_RULES);
    }
    return m.ok == -1 && strcmp(m.stage, "success") &&
           (m.namespace_dirty == 0 || m.namespace_dirty == 1) &&
           m.phase >= static_cast<int>(MountPhase::NAMESPACE_ENTERED) &&
           m.phase <= static_cast<int>(MountPhase::ROLLING_BACK) &&
           !(phase_may_have_dirty_namespace(confirmed) &&
             m.phase == static_cast<int>(MountPhase::NAMESPACE_ENTERED));
}

static MountStatus await_mount_result(int fd, pid_t child) {
    const int64_t started = mount_now_ms();
    MountPhase phase = MountPhase::PREPARE;
    int index = -1;
    int64_t phase_start = started;
    const auto failure = [&](const char *stage, int error) {
        return make_mount_status(-1, stage, error, index, nullptr, nullptr, phase,
                                 phase_may_have_dirty_namespace(phase));
    };
    MountStatus status{};
    bool got_result = false;
#ifndef NDEBUG
    ChildStep last_step = ChildStep::Count;
#endif
    for (;;) {
        const int phase_ms = 1000 * mount_transaction::timeout_seconds(
                static_cast<mount_transaction::Phase>(phase));
        const auto remaining = std::min(started + mount_transaction::kTransactionTimeoutMs,
                                        phase_start + phase_ms) - mount_now_ms();
        pollfd event{fd, POLLIN, 0};
        const int ready = remaining > 0 ? poll(&event, 1, static_cast<int>(remaining)) : 0;
        if (ready == 0) {
            status = failure("child_result_timeout", ETIMEDOUT);
            break;
        }
        if (ready < 0) {
            if (errno == EINTR) continue;
            status = failure("child_channel_error", errno);
            break;
        }
        MountStatus message{};
        const auto size = recv(fd, &message, sizeof(message), MSG_DONTWAIT | MSG_TRUNC);
        if (size < 0) {
            if (errno == EINTR || errno == EAGAIN) continue;
            status = failure("child_channel_error", errno);
            break;
        }
        if (size == 0) {
            status = failure("child_exited", EPIPE);
            break;
        }
#ifndef NDEBUG
        if (size == sizeof(StepPacket)) {
            StepPacket packet{};
            memcpy(&packet, &message, sizeof(packet));
            if (packet.magic == kStepMagic && packet.step < ChildStep::Count) {
                last_step = packet.step;
                continue;
            }
        }
#endif
        if (size != sizeof(message) || message.schema_version != kMountStatusSchemaVersion) {
            status = failure("child_protocol_error", EPROTO);
            break;
        }
        if (message.message_type == static_cast<int>(MountMessageType::RESULT)) {
            if (!valid_child_result(message, phase)) {
                status = failure("child_protocol_error", EPROTO);
                break;
            }
            status = message;
            got_result = true;
            break;
        }
        if (message.message_type != static_cast<int>(MountMessageType::PROGRESS) ||
            message.phase < static_cast<int>(MountPhase::NAMESPACE_ENTERED) ||
            message.phase > static_cast<int>(MountPhase::ROLLING_BACK) ||
            (phase_may_have_dirty_namespace(phase) &&
             message.phase == static_cast<int>(MountPhase::NAMESPACE_ENTERED))) {
            status = failure("child_protocol_error", EPROTO);
            break;
        }
        const auto next = static_cast<MountPhase>(message.phase);
        if (next == MountPhase::MUTATING_BASELINE) {
            const char ack = 1;
            if (send(fd, &ack, 1, MSG_NOSIGNAL | MSG_DONTWAIT) != 1) {
                status = failure("child_channel_error", errno);
                break;
            }
        }
        if (phase != next) phase_start = mount_now_ms();
        phase = next;
        index = message.index;
    }
    status.elapsed_ms = static_cast<int>(mount_now_ms() - started);
    close(fd);
    reap_mount_child(child, status, !got_result && strcmp(status.stage, "child_exited") != 0);
    return status;
}

/// 解析 /proc/<pid>/stat 第 22 字段（starttime）：PID 被系统复用后该值必然变化。
static bool read_process_start_time(pid_t pid, unsigned long long *start_time) {
    if (pid <= 0 || start_time == nullptr) {
        errno = EINVAL;
        return false;
    }
    char path[64];
    snprintf(path, sizeof(path), "/proc/%d/stat", pid);
    const int fd = TEMP_FAILURE_RETRY(sys_open(path, O_RDONLY | O_CLOEXEC, 0));
    if (fd < 0) return false;
    char stat[4096];
    const ssize_t length = TEMP_FAILURE_RETRY(sys_read(fd, stat, sizeof(stat) - 1));
    const int saved_errno = errno;
    sys_close(fd);
    if (length <= 0) {
        errno = length < 0 ? saved_errno : EIO;
        return false;
    }
    stat[length] = '\0';
    // comm 字段可含空格与括号，从最后一个 ')' 之后开始才是数字字段。
    char *cursor = strrchr(stat, ')');
    if (cursor == nullptr || cursor[1] != ' ') {
        errno = EINVAL;
        return false;
    }
    cursor += 2;
    for (int field = 3; field <= 22; ++field) {
        while (*cursor == ' ') ++cursor;
        if (*cursor == '\0') break;
        char *end = cursor;
        while (*end != '\0' && *end != ' ') ++end;
        if (field == 22) {
            const char saved = *end;
            *end = '\0';
            char *parse_end = nullptr;
            errno = 0;
            const unsigned long long value = strtoull(cursor, &parse_end, 10);
            *end = saved;
            if (errno != 0 || parse_end == cursor || parse_end != end || value == 0) {
                errno = EINVAL;
                return false;
            }
            *start_time = value;
            return true;
        }
        cursor = end;
    }
    errno = EINVAL;
    return false;
}

static bool read_process_uid(pid_t pid, uid_t *uid) {
    if (pid <= 0 || uid == nullptr) {
        errno = EINVAL;
        return false;
    }
    char path[64];
    snprintf(path, sizeof(path), "/proc/%d/status", pid);
    const int fd = TEMP_FAILURE_RETRY(sys_open(path, O_RDONLY | O_CLOEXEC, 0));
    if (fd < 0) return false;
    char status[4096];
    const ssize_t length = TEMP_FAILURE_RETRY(sys_read(fd, status, sizeof(status) - 1));
    const int saved_errno = errno;
    sys_close(fd);
    if (length <= 0) {
        errno = length < 0 ? saved_errno : EIO;
        return false;
    }
    status[length] = '\0';
    const char *line = strstr(status, "\nUid:\t");
    if (line == nullptr) {
        errno = EINVAL;
        return false;
    }
    line += strlen("\nUid:\t");
    char *end = nullptr;
    errno = 0;
    const unsigned long value = strtoul(line, &end, 10);
    if (errno != 0 || end == line || value > INT_MAX || (*end != '\t' && *end != ' ')) {
        errno = EINVAL;
        return false;
    }
    *uid = static_cast<uid_t>(value);
    return true;
}

/// 双读收敛的目标身份采集：前后 starttime 一致且 UID 匹配才采信，
/// 防止读取间隙目标死亡且 PID 被系统复用导致张冠李戴。
bool Mount::sample_identity(int pid, unsigned int *uid, unsigned long long *start_time) {
    unsigned long long before = 0;
    unsigned long long after = 0;
    uid_t observed_uid = 0;
    if (!read_process_start_time(pid, &before) ||
        !read_process_uid(pid, &observed_uid) ||
        !read_process_start_time(pid, &after)) {
        return false;
    }
    if (before != after) {
        errno = ESTALE;
        return false;
    }
    *uid = observed_uid;
    *start_time = after;
    return true;
}

static bool read_target_identity(pid_t pid, uid_t expected_uid, unsigned long long *start_time) {
    uid_t observed = 0;
    if (!Mount::sample_identity(pid, &observed, start_time)) return false;
    if (observed == expected_uid) return true;
    errno = ESTALE;
    return false;
}

// 返回 [实际 UID, starttime]。负值区分已退出、采样变化和不可读，不能当成普通 UID。
jlongArray Mount::process_identity(JNIEnv *env, jclass, jint pid, jboolean await_app) {
    uid_t uid = 0;
    unsigned long long start = 0;
    bool valid = sample_identity(pid, &uid, &start);
    // 冷启动日志可能早于 zygote 完成身份切换。只在原进程仍存活时继续。
    if (valid && await_app && uid == 0) {
        const auto original = start;
        int error = 0;
        valid = wait_zygote(pid, &error) == ZygoteWaitResult::OK;
        if (!valid) errno = error;
        else if ((valid = sample_identity(pid, &uid, &start)) && start != original) {
            valid = false;
            errno = ESTALE;
        }
    }
    jlong values[2] = {static_cast<jlong>(uid), static_cast<jlong>(start)};
    if (!valid) {
        const int error = errno;
        values[0] = error == ESTALE ? -3 :
                classify_target_path_error(pid, error) == ZygoteWaitResult::GONE ? -2 : -1;
        values[1] = error;
    }
    auto result = env->NewLongArray(2);
    if (result) env->SetLongArrayRegion(result, 0, 2, values);
    return result;
}

// 在复核前取得 pidfd，避免复核和发信号之间 PID 被复用。
// 不支持 pidfd 的内核沿用 starttime 复核，并额外校验 UID。
static void terminate_target_if_same(pid_t pid, uid_t uid, unsigned long long expected_start_time,
                                     MountStatus &status) {
    const auto record = [&](const char *reason, bool resolved, int error = 0) {
        copy_status_value(status.disposition, sizeof(status.disposition), reason);
        status.disposition_errno = error;
        // 兼容旧客户端。true 表示原目标已处置，无须追加整包强停。
        status.target_terminated = resolved;
    };
    android::base::unique_fd handle(static_cast<int>(syscall(__NR_pidfd_open, pid, 0)));
    const int open_error = errno;
    if (handle.get() < 0 && open_error == ESRCH) return record("already_gone", true);
    unsigned long long observed = 0;
    if (!read_target_identity(pid, uid, &observed)) {
        const int error = errno;
        if (error == ESTALE) return record("identity_changed", true);
        if (sys_kill(pid, 0) < 0 && errno == ESRCH) return record("already_gone", true);
        return record("identity_error", false, error);
    }
    if (observed != expected_start_time) return record("identity_changed", true);
    if (handle.get() < 0 && open_error != ENOSYS) {
        return record("pidfd_error", false, open_error);
    }
    const auto result = handle.get() >= 0
            ? syscall(__NR_pidfd_send_signal, handle.get(), SIGKILL, nullptr, 0)
            : sys_kill(pid, SIGKILL);
    if (result == 0) return record("signal_sent", true);
    if (errno == ESRCH) return record("already_gone", true);
    record("signal_failed", false, errno);
}

// 只识别当前用户同一 FUSE 卷的可逆叠挂。未知布局不操作源挂载。
enum class RecordingSource { ORIGINAL, OVERLAY, ABSENT, UNKNOWN };

static RecordingSource recording_source(const std::string &target, uid_t user) {
    FILE *info = fopen("/proc/self/mountinfo", "re");
    if (!info) return RecordingSource::UNKNOWN;
    const auto volume = StringPrintf("/mnt/user/%d/emulated", user);
    const auto root = StringPrintf("/%d/Android/data", user);
    int lower = -1, upperParent = -2, count = 0;
    std::string fuseDevice, overlayDevice;
    char *line = nullptr;
    size_t length = 0;
    while (getline(&line, &length, info) >= 0) {
        if (!strstr(line, volume.c_str())) continue;
        int id, parent;
        char path[128], source[128], device[32];
        if (sscanf(line, "%d %d %31s %127s %127s", &id, &parent, device, source, path) != 5) continue;
        const bool fuse = strstr(line, " - fuse /dev/fuse ") != nullptr;
        if (volume == path && fuse) fuseDevice = device;
        if (target != path) continue;
        ++count;
        if (fuse && root == source) {
            upperParent = parent;
            overlayDevice = device;
        } else if ((strstr(line, " - f2fs ") || strstr(line, " - ext4 ")) &&
                   (root == source || "/media" + root == source)) {
            lower = id;
        }
    }
    const bool complete = feof(info) && !ferror(info);
    free(line);
    fclose(info);
    if (!complete) return RecordingSource::UNKNOWN;
    if (count == 0) return RecordingSource::ABSENT;
    if (lower > 0 && count == 1) return RecordingSource::ORIGINAL;
    if (lower > 0 && count == 2 && lower == upperParent && overlayDevice == fuseDevice)
        return RecordingSource::OVERLAY;
    return RecordingSource::UNKNOWN;
}

/// 从用户源视图重建 /storage，保留原挂载子树。
static MountStatus restore_storage_baseline(bool useSdcardFs, const std::string &storage,
                                            const std::string &storageSource,
                                            const std::string &userSource) {
    if (TEMP_FAILURE_RETRY(
            umount2("/storage/"_iobfs.c_str(), UMOUNT_NOFOLLOW | MNT_DETACH)) < 0 &&
        errno != EINVAL && errno != ENOENT) {
        return make_mount_status(-1, "unmount_storage", errno, -1, nullptr,
                                 "/storage/"_iobfs.c_str(), MountPhase::MUTATING_BASELINE);
    }
    if (useSdcardFs) {
        if (TEMP_FAILURE_RETRY(
                mount(storageSource.c_str(), storage.c_str(), nullptr, MS_BIND | MS_REC,
                      nullptr))) {
            return make_mount_status(-1, "remount_storage", errno, -1,
                                     storageSource.c_str(), storage.c_str(),
                                     MountPhase::MUTATING_BASELINE);
        }
        if (TEMP_FAILURE_RETRY(
                mount(nullptr, storage.c_str(), nullptr, MS_REC | MS_SLAVE, nullptr))) {
            return make_mount_status(-1, "remount_storage_slave", errno, -1, nullptr,
                                     storage.c_str(), MountPhase::MUTATING_BASELINE);
        }
        if (TEMP_FAILURE_RETRY(
                mount(userSource.c_str(), "/storage/self"_iobfs.c_str(), nullptr, MS_BIND,
                      nullptr))) {
            return make_mount_status(-1, "mount_storage_self", errno, -1,
                                     userSource.c_str(), "/storage/self"_iobfs.c_str(),
                                     MountPhase::MUTATING_BASELINE);
        }
    } else if (TEMP_FAILURE_RETRY(
            mount(userSource.c_str(), storage.c_str(), nullptr, MS_BIND | MS_REC, nullptr))) {
        return make_mount_status(-1, "remount_storage", errno, -1, userSource.c_str(),
                                 storage.c_str(), MountPhase::MUTATING_BASELINE);
    }
    return make_mount_status(0, "success", 0, -1, nullptr, nullptr,
                             MountPhase::BASELINE_READY);
}

static void fail_namespace_entry(int sock, pid_t pid, int error) {
    // ns/mnt 不可读时仍可能有活进程，只有 PID 目录也消失才按退出处理。
    const bool gone = classify_target_path_error(pid, error) == ZygoteWaitResult::GONE;
    fail_child(sock, gone ? "target_gone" : "setns", error == 0 ? EPERM : error,
               -1, nullptr, nullptr, MountPhase::NAMESPACE_ENTERED);
}

static bool switch_mnt_ns(const char *path) {
    int nsFd = TEMP_FAILURE_RETRY(sys_open(path, O_RDONLY | O_CLOEXEC, 0));
    if (nsFd == -1) {
        return false;
    }
    if (setns(nsFd, CLONE_NEWNS) != 0) {
        const int error = errno;
        sys_close(nsFd);
        errno = error;
        return false;
    }
    // sys_fork 子进程继承了多线程父进程的 fdsan 标签快照。
    // 仅对本函数 sys_open 获得的独占描述符使用配对的 sys_close。
    sys_close(nsFd);
    return true;
}

namespace Mount {
    static MountStatus bind_mount_internal(JNIEnv *env, jint pid, jint uid,
                                           jboolean unmountDataRestriction,
                                           jboolean fuseBypass, jobjectArray jsources,
                                           jobjectArray jtargets, jlong expectedStart = 0) {
        /// @see /system/vold/Utils.cpp IsSdcardfsUsed()
        const bool useSdcardFs = !storage_platform::is_fuse_available();
        const uid_t user_id = uid / AID_USER_OFFSET;
        const std::string storage = "/storage"_iobfs.c_str();
        const std::string storageSource = "/mnt/runtime/write"_iobfs.c_str();
        const std::string userSource = StringPrintf("/mnt/user/%d"_iobfs.c_str(), user_id);

        if (jsources == nullptr || jtargets == nullptr ||
            env->GetArrayLength(jsources) != env->GetArrayLength(jtargets)) {
            return make_mount_status(-1, "invalid_args", EINVAL, -1, nullptr, nullptr,
                                     MountPhase::PREPARE);
        }
        int wait_errno = 0;
        const ZygoteWaitResult wait_result = wait_zygote(pid, &wait_errno);
        if (wait_result != ZygoteWaitResult::OK) {
            const char *stage = "wait_zygote_error";
            if (wait_result == ZygoteWaitResult::GONE) {
                stage = "target_gone";
            } else if (wait_result == ZygoteWaitResult::TIMEOUT) {
                stage = "wait_zygote";
            }
            const int error = wait_errno != 0 ? wait_errno : EIO;
            return make_mount_status(-1, stage, error, -1, nullptr, nullptr,
                                     MountPhase::PREPARE);
        }
        // 事务登记目标身份：starttime 在 PID 复用后必然变化，是全流程防误伤的锚点。
        unsigned long long target_start_time = 0;
        if (!read_target_identity(pid, static_cast<uid_t>(uid), &target_start_time)) {
            const TargetIdentityFailure failure =
                    classify_target_identity_failure(pid, errno);
            return make_mount_status(-1, failure.stage, failure.error, -1, nullptr,
                                     nullptr, MountPhase::PREPARE);
        }
        if (expectedStart > 0 && static_cast<unsigned long long>(expectedStart) != target_start_time) {
            return make_mount_status(-1, "target_identity", ESTALE, -1, nullptr, nullptr,
                                     MountPhase::PREPARE);
        }
        int sv[2];
        if (socketpair(AF_UNIX, SOCK_SEQPACKET | SOCK_CLOEXEC, 0, sv) != 0) {
            LOGE("%s"_iobfs.c_str(), "Failed to create Unix-domain socket pair"_iobfs.c_str());
            return make_mount_status(-1, "socketpair", errno, -1, nullptr, nullptr,
                                     MountPhase::NAMESPACE_ENTERED);
        }
        int child_pid = sys_fork();
        if (child_pid < 0) {
            const int error = errno;
            close(sv[0]);
            close(sv[1]);
            return make_mount_status(-1, "fork", error, -1, nullptr, nullptr, MountPhase::PREPARE);
        }
        if (child_pid > 0) {
            close(sv[1]);
            auto status = await_mount_result(sv[0], child_pid);
            if (status.namespace_dirty) {
                terminate_target_if_same(pid, static_cast<uid_t>(uid), target_start_time, status);
            }
            return status;
        }
        sys_close(sv[0]);
        int sock = sv[1];
        // In the child process we switch to the new namespace and start mounting,
        // so that all mount operations will not affect parent process.
        mark_step(sock, ChildStep::Identity);
        const auto namespace_path = StringPrintf("/proc/%d/ns/mnt"_iobfs.c_str(), pid);
        if (!switch_mnt_ns(namespace_path.c_str())) {
            fail_namespace_entry(sock, pid, errno);
        }
        // setns 后二次确认身份：采集与进入之间目标若死亡且 PID 被复用，
        // 继续操作会把挂载打进无关进程的 namespace。
        unsigned long long confirmed_start_time = 0;
        if (!read_target_identity(pid, static_cast<uid_t>(uid), &confirmed_start_time)) {
            const TargetIdentityFailure failure =
                    classify_target_identity_failure(pid, errno);
            fail_child(sock, failure.stage, failure.error, -1, nullptr, nullptr,
                       MountPhase::NAMESPACE_ENTERED);
        }
        if (confirmed_start_time != target_start_time) {
            // 成功读取到的身份锚点不同，明确作为已确认的 PID 身份替换处理。
            fail_child(sock, "target_identity", ESTALE, -1, nullptr, nullptr,
                       MountPhase::NAMESPACE_ENTERED);
        }
#ifdef REMOUNT_STORAGE
        write_mount_progress(sock, MountPhase::NAMESPACE_ENTERED);
        const std::string androidDataFuseDir = StringPrintf(
                "/mnt/user/%d/emulated/%d/Android/data"_iobfs.c_str(), user_id, user_id);
        // 必须先恢复源视图，再递归复制 /mnt/user。重复启用不叠加新的覆盖层。
        mark_step(sock, ChildStep::MountInfo);
        const auto recording = useSdcardFs || fuseBypass ? RecordingSource::ABSENT
                : recording_source(androidDataFuseDir, user_id);
        if (recording == RecordingSource::UNKNOWN && unmountDataRestriction) {
            fail_child(sock, "recording_source_unknown", EINVAL, -1, nullptr,
                       androidDataFuseDir.c_str(), MountPhase::NAMESPACE_ENTERED);
        }
        write_mount_progress(sock, MountPhase::MUTATING_BASELINE);
        const bool overlay = recording == RecordingSource::OVERLAY;
        if (overlay && !unmountDataRestriction &&
            TEMP_FAILURE_RETRY(umount2(androidDataFuseDir.c_str(), UMOUNT_NOFOLLOW | MNT_DETACH))) {
            fail_child(sock, "restore_recording_source", errno, -1, nullptr,
                       androidDataFuseDir.c_str(), MountPhase::MUTATING_BASELINE);
        }
        mark_step(sock, ChildStep::Baseline);
        const auto baseline = restore_storage_baseline(
                useSdcardFs, storage, storageSource, userSource);
        if (baseline.ok != 0) {
            // 首次恢复失败时再尝试一次，尽量避免目标 namespace 留在无 /storage 状态。
            mark_step(sock, ChildStep::Recovery);
            const auto recovery = restore_storage_baseline(
                    useSdcardFs, storage, storageSource, userSource);
            if (recovery.ok != 0) {
                LOGE("Failed to restore storage baseline after %s: %s"_iobfs.c_str(),
                     baseline.stage, strerror(recovery.err));
                fail_child(sock, "baseline_recovery_failed", recovery.err, recovery.index,
                           recovery.source, recovery.target, MountPhase::MUTATING_BASELINE,
                           true);
            }
            write_mount_progress(sock, MountPhase::BASELINE_READY);
            fail_child(sock, baseline.stage, baseline.err, baseline.index,
                       baseline.source, baseline.target, MountPhase::MUTATING_BASELINE);
        }
        write_mount_progress(sock, MountPhase::BASELINE_READY);

        // 变异阶段按标记撤销源路径覆盖，再重建 /storage。
        bool dataOverlayMounted = false;
        bool obbBypassMounted = false;

        const std::string androidObbFuseDir = StringPrintf(
                "/mnt/user/%d/emulated/%d/Android/obb"_iobfs.c_str(), user_id, user_id);

        const auto rollback_and_fail = [&](const char *stage, int err, int index = -1,
                                           const char *source = nullptr,
                                           const char *target = nullptr) -> void {
            write_mount_progress(sock, MountPhase::ROLLING_BACK);
            // P0：bypass 卸载返回值不可丢弃。EBUSY 残留而后续 baseline 恰成功时，
            // rollback.ok==0 会掩盖残留导致 dirty=false 误判干净。
            bool bypassCleanupFailed = false;
            if (dataOverlayMounted) {
                if (TEMP_FAILURE_RETRY(
                        umount2(androidDataFuseDir.c_str(), UMOUNT_NOFOLLOW | MNT_DETACH)) != 0 &&
                    errno != EINVAL && errno != ENOENT) {
                    bypassCleanupFailed = true;
                    LOGE("Rollback bypass data umount failed: %s"_iobfs.c_str(), strerror(errno));
                }
            }
            if (obbBypassMounted) {
                if (TEMP_FAILURE_RETRY(
                        umount2(androidObbFuseDir.c_str(), UMOUNT_NOFOLLOW | MNT_DETACH)) != 0 &&
                    errno != EINVAL && errno != ENOENT) {
                    bypassCleanupFailed = true;
                    LOGE("Rollback bypass obb umount failed: %s"_iobfs.c_str(), strerror(errno));
                }
            }
            mark_step(sock, ChildStep::Rollback);
            const auto rollback = restore_storage_baseline(
                    useSdcardFs, storage, storageSource, userSource);
            if (rollback.ok != 0) {
                LOGE("Rollback failed after %s at %s: %s"_iobfs.c_str(), stage,
                     rollback.stage, strerror(rollback.err));
            }
            const bool namespace_dirty = rollback.ok != 0 || bypassCleanupFailed;
            if (namespace_dirty) {
                fail_child(sock, "namespace_rollback_failed",
                           rollback.ok != 0 ? rollback.err : err,
                           index, source, target, MountPhase::ROLLING_BACK, true);
            }
            write_mount_progress(sock, MountPhase::BASELINE_READY);
            fail_child(sock, stage, err, index, source, target, MountPhase::APPLYING_RULES);
        };

        mark_step(sock, ChildStep::Overlay);
        // some little tricks on the system with FUSE enabled
        if (!useSdcardFs) {
            // unmount /Android/data to intercept filesystem operations in app-specific dir.
            if (unmountDataRestriction && recording == RecordingSource::ORIGINAL) {
                const std::string androidDataDir = StringPrintf(
                        "/storage/emulated/%d/Android/data"_iobfs.c_str(), user_id);
                // 只移除 /storage 副本中的直挂。用露出的 FUSE 目录覆盖源路径，
                // 保留该进程原有的下层挂载及其隔离属性，关闭时只需弹出覆盖层。
                if (TEMP_FAILURE_RETRY(
                        umount2(androidDataDir.c_str(), UMOUNT_NOFOLLOW | MNT_DETACH)) == 0) {
                    if (TEMP_FAILURE_RETRY(mount(androidDataDir.c_str(), androidDataFuseDir.c_str(),
                                                 nullptr, MS_BIND, nullptr))) {
                        rollback_and_fail("recording_source_overlay", errno, -1,
                                          androidDataDir.c_str(), androidDataFuseDir.c_str());
                    }
                    dataOverlayMounted = true;
                } else {
                    rollback_and_fail("unmount_data_restriction_storage", errno, -1,
                                      nullptr, androidDataDir.c_str());
                }
            }
            if (fuseBypass) {
                const std::string androidDataSourceDir = StringPrintf(
                        "/data/media/%d/Android/data"_iobfs.c_str(), user_id);
                if (TEMP_FAILURE_RETRY(
                        mount(androidDataSourceDir.c_str(), androidDataFuseDir.c_str(), nullptr,
                              MS_BIND | MS_REC, nullptr))) {
                    LOGE("Failed to mount %s to %s: %s"_iobfs.c_str(),
                         androidDataSourceDir.c_str(), androidDataFuseDir.c_str(), strerror(errno));
                    rollback_and_fail("fuse_bypass_data_source", errno, -1,
                                      androidDataSourceDir.c_str(),
                                      androidDataFuseDir.c_str());
                }
                dataOverlayMounted = true;
                const std::string androidObbSourceDir = StringPrintf(
                        "/data/media/%d/Android/obb"_iobfs.c_str(), user_id);
                if (TEMP_FAILURE_RETRY(
                        mount(androidObbSourceDir.c_str(), androidObbFuseDir.c_str(), nullptr,
                              MS_BIND | MS_REC, nullptr))) {
                    LOGE("Failed to mount %s to %s: %s"_iobfs.c_str(),
                         androidObbSourceDir.c_str(), androidObbFuseDir.c_str(), strerror(errno));
                    rollback_and_fail("fuse_bypass_obb_source", errno, -1,
                                      androidObbSourceDir.c_str(), androidObbFuseDir.c_str());
                }
                obbBypassMounted = true;

                const std::string androidDataDir = StringPrintf(
                        "/storage/emulated/%d/Android/data"_iobfs.c_str(), user_id);
                if (TEMP_FAILURE_RETRY(
                        mount(androidDataFuseDir.c_str(), androidDataDir.c_str(), nullptr,
                              MS_BIND | MS_REC, nullptr))) {
                    LOGE("Failed to mount %s to %s: %s"_iobfs.c_str(),
                         androidDataFuseDir.c_str(), androidDataDir.c_str(), strerror(errno));
                    rollback_and_fail("fuse_bypass_data_target", errno, -1,
                                      androidDataFuseDir.c_str(), androidDataDir.c_str());
                }
                const std::string androidObbDir = StringPrintf(
                        "/storage/emulated/%d/Android/obb"_iobfs.c_str(), user_id);
                if (TEMP_FAILURE_RETRY(
                        mount(androidObbFuseDir.c_str(), androidObbDir.c_str(), nullptr,
                              MS_BIND | MS_REC, nullptr))) {
                    LOGE("Failed to mount %s to %s: %s"_iobfs.c_str(),
                         androidObbFuseDir.c_str(), androidObbDir.c_str(), strerror(errno));
                    rollback_and_fail("fuse_bypass_obb_target", errno, -1,
                                      androidObbFuseDir.c_str(), androidObbDir.c_str());
                }
            }
        }
#endif // REMOUNT_STORAGE
        mark_step(sock, ChildStep::Rules);
        // Mount as user wish.
        for (int i = 0, length = env->GetArrayLength(jsources); i < length; i++) {
            write_mount_progress(sock, MountPhase::APPLYING_RULES, i);
            auto jsource = (jstring) env->GetObjectArrayElement(jsources, i);
            if (jsource == nullptr) {
                rollback_and_fail("invalid_source", EINVAL, i);
            }
            const char *source = env->GetStringUTFChars(jsource, nullptr);
            if (source == nullptr) {
                rollback_and_fail("invalid_source", EINVAL, i);
            }
            auto jtarget = (jstring) env->GetObjectArrayElement(jtargets, i);
            if (jtarget == nullptr) {
                rollback_and_fail("invalid_target", EINVAL, i, source);
            }
            const char *target = env->GetStringUTFChars(jtarget, nullptr);
            if (target == nullptr) {
                rollback_and_fail("invalid_target", EINVAL, i, source);
            }
            if (!is_storage_path(source)) {
                rollback_and_fail("invalid_source", EINVAL, i, source, target);
            }
            if (!is_storage_path(target)) {
                rollback_and_fail("invalid_target", EINVAL, i, source, target);
            }
            const std::string mnt_source = (useSdcardFs ? storageSource : userSource) +
                                           std::string(source).substr(storage.length(),
                                                                      strlen(source));
            if (TEMP_FAILURE_RETRY(
                    mount(mnt_source.c_str(), target, nullptr, MS_BIND | MS_REC, nullptr))) {
                LOGE("Failed to mount %s to %s: %s"_iobfs.c_str(),
                     mnt_source.c_str(), target, strerror(errno));
                rollback_and_fail("mount_rule", errno, i, mnt_source.c_str(), target);
            }
            env->ReleaseStringUTFChars(jsource, source);
            env->ReleaseStringUTFChars(jtarget, target);
            env->DeleteLocalRef(jsource);
            env->DeleteLocalRef(jtarget);
        }
        mark_step(sock, ChildStep::Result);
        write_mount_status(sock, make_mount_status(0, "success", 0, -1, nullptr, nullptr,
                                                   MountPhase::COMPLETED));
        sys_close(sock);
        sys__exit(0);
        return make_mount_status(0, "success");
    }

    jboolean bind_mount(JNIEnv *env, jclass clazz, jint pid, jint uid,
                        jboolean unmountDataRestriction,
                        jboolean fuseBypass, jobjectArray jsources, jobjectArray jtargets) {
        return bind_mount_internal(env, pid, uid, unmountDataRestriction, fuseBypass,
                                   jsources, jtargets).ok == 0;
    }

    jstring bind_mount_status(JNIEnv *env, jclass clazz, jint pid, jint uid, jlong expectedStart,
                              jboolean unmountDataRestriction,
                              jboolean fuseBypass, jobjectArray jsources, jobjectArray jtargets) {
        const auto status = bind_mount_internal(env, pid, uid, unmountDataRestriction, fuseBypass,
                                                jsources, jtargets, expectedStart);
        const auto json = mount_status_to_json(status, pid, uid);
        return env->NewStringUTF(json.c_str());
    }
}  // namespace Mount
