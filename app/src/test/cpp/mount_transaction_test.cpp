// 独立 Android NDK 测试。包含实现以覆盖真实的等待、身份复核和回收路径。
// 使用 Android API 26+ clang++（29+ 额外验证 fdsan），
// 选项 -std=gnu++20 -ffunction-sections -fdata-sections
// -Wl,--gc-sections -Iapp/src/main/cpp/include -static-libstdc++ -llog 编译。
// 不挂载，不操作测试子进程以外的任何进程。
#include <cassert>
#include <cerrno>
#include <sched.h>
#include <android/fdsan.h>
#include "android-base/stringprintf.cpp"

static int expected_fd = -1;
static bool simulate_failure;
static int simulated_setns(int fd, int type) {
    assert(type == CLONE_NEWNS && fd == expected_fd);
#if __ANDROID_API__ >= 29
    assert(android_fdsan_get_owner_tag(fd) == 123);
#endif
    errno = EPERM;
    return simulate_failure ? -1 : 0;
}

#define setns simulated_setns
#include "../../main/cpp/Mount.cpp"
#undef setns

template<typename Child>
static MountStatus run_child(Child run) {
    int fds[2];
    assert(socketpair(AF_UNIX, SOCK_SEQPACKET | SOCK_CLOEXEC, 0, fds) == 0);
    const pid_t pid = sys_fork();
    assert(pid >= 0);
    if (pid == 0) {
        sys_close(fds[0]);
        run(fds[1]);
        sys__exit(0);
    }
    close(fds[1]);
    const auto status = await_mount_result(fds[0], pid);
    assert(waitpid(pid, nullptr, WNOHANG) == -1 && errno == ECHILD);
    return status;
}

static void enter_mutation(int fd) {
    write_mount_progress(fd, MountPhase::NAMESPACE_ENTERED);
    write_mount_progress(fd, MountPhase::MUTATING_BASELINE);
    write_mount_progress(fd, MountPhase::BASELINE_READY);
}

int main() {
#if __ANDROID_API__ >= 29
    // 在隔离子进程构造标签残留，分别经过 setns 成功、失败路径。
    // 只替换 setns，用 /dev/null 真实执行 open 和 close，避免要求 Root。
    const auto tagged = run_child([](int) {
        android_fdsan_set_error_level(ANDROID_FDSAN_ERROR_LEVEL_FATAL);
        expected_fd = sys_open("/dev/null", O_RDONLY, 0);
        assert(expected_fd >= 0);
        android_fdsan_exchange_owner_tag(expected_fd, 0, 123);
        assert(sys_close(expected_fd) == 0);
        for (int i = 0; i < 256; ++i) {
            simulate_failure = i % 2;
            assert(switch_mnt_ns("/dev/null") == !simulate_failure);
            if (simulate_failure) assert(errno == EPERM);
            assert(fcntl(expected_fd, F_GETFD) < 0 && errno == EBADF);
        }
        sys__exit(0);
    });
    assert(tagged.child_exit == 0 && tagged.child_signal == 0);
#endif
    // ns/mnt 缺失但 PID 仍在，保留真实失败及原始 errno。
    const auto live = run_child([](int fd) { fail_namespace_entry(fd, getpid(), ENOENT); });
    assert(!strcmp(live.stage, "setns") && live.err == ENOENT && !live.namespace_dirty);
    const auto good = run_child([](int fd) {
        enter_mutation(fd);
        usleep(1200000);
        write_mount_status(fd, make_mount_status(0, "success", 0, -1, nullptr,
                                                 nullptr, MountPhase::COMPLETED));
    });
    assert(good.ok == 0 && good.elapsed_ms >= 1200 && good.child_exit == 0);
    const auto empty = run_child([](int fd) {
        enter_mutation(fd);
        mark_step(fd, ChildStep::Rules);
        mark_step(fd, ChildStep::Result);
        write_mount_status(fd, make_mount_status(0, "success", 0, -1, nullptr,
                                                 nullptr, MountPhase::COMPLETED));
    });
    assert(empty.ok == 0 && !empty.namespace_dirty);
    const auto gone = run_child([](int) { sys__exit(42); });
    assert(!strcmp(gone.stage, "child_exited") && gone.child_exit == 42 && !gone.namespace_dirty);
    const auto bad = run_child([](int fd) { write(fd, "x", 1); });
    assert(!strcmp(bad.stage, "child_protocol_error") && !bad.namespace_dirty);
    for (int mode = 0; mode < 3; ++mode) {
        const auto invalid = run_child([mode](int fd) {
            enter_mutation(fd);
            auto result = make_mount_status(0, "success", 0, -1, nullptr, nullptr,
                                            MountPhase::COMPLETED);
            if (mode == 0) result = MountStatus{};
            if (mode == 1) result.namespace_dirty = 1;
            if (mode == 2) result.phase = static_cast<int>(MountPhase::PREPARE);
            result.schema_version = kMountStatusSchemaVersion;
            write_mount_status(fd, result);
        });
        assert(invalid.namespace_dirty && !strcmp(invalid.stage, "child_protocol_error"));
    }
    const auto died = run_child([](int fd) {
        enter_mutation(fd);
        write_mount_progress(fd, MountPhase::APPLYING_RULES, 2);
        sys_kill(sys_getpid(), SIGKILL);
    });
    assert(died.namespace_dirty && died.index == 2 && died.child_signal == SIGKILL);
    const auto clean = run_child([](int) { sleep(5); });
    assert(!clean.namespace_dirty && clean.err == ETIMEDOUT);
    assert(clean.elapsed_ms >= 3000 && clean.elapsed_ms < 5000);
    // 持续发送子步骤也不能延长同一个阶段的 15 秒期限。
    const auto dirty = run_child([](int fd) {
        enter_mutation(fd);
        for (int i = 0; i < 18; ++i) {
            mark_step(fd, i % 2 ? ChildStep::Rules : ChildStep::Overlay);
            sleep(1);
        }
    });
    assert(dirty.namespace_dirty && dirty.err == ETIMEDOUT);
    assert(dirty.elapsed_ms >= 15000 && dirty.elapsed_ms < 18000);
    assert(dirty.phase == static_cast<int>(MountPhase::BASELINE_READY));
    assert(!strcmp(dirty.stage, "child_result_timeout"));
    const pid_t child = sys_fork();
    assert(child >= 0);
    if (!child) {
        sleep(5);
        sys__exit(1);
    }
    unsigned long long start = 0;
    assert(read_target_identity(child, getuid(), &start));
    unsigned int observedUid = 0;
    unsigned long long observedStart = 0;
    assert(Mount::sample_identity(child, &observedUid, &observedStart));
    assert(observedUid == getuid() && observedStart == start && start > 0);
    assert(!read_target_identity(child, getuid() + 1, &observedStart) && errno == ESTALE);
    MountStatus disposition{};
    const int slot = sys_open("/dev/null", O_RDONLY, 0);
    assert(slot >= 0 && sys_close(slot) == 0);
    for (int i = 0; i < 32; ++i) {
        terminate_target_if_same(child, getuid(), start + 1, disposition);
        assert(sys_open("/dev/null", O_RDONLY, 0) == slot && sys_close(slot) == 0);
    }
    assert(!strcmp(disposition.disposition, "identity_changed") && kill(child, 0) == 0);
    terminate_target_if_same(child, getuid(), start, disposition);
    assert(!strcmp(disposition.disposition, "signal_sent"));
    int code;
    assert(waitpid(child, &code, 0) == child && WIFSIGNALED(code) && WTERMSIG(code) == SIGKILL);
    terminate_target_if_same(child, getuid(), start, disposition);
    assert(!strcmp(disposition.disposition, "already_gone"));
    assert(!Mount::sample_identity(child, &observedUid, &observedStart));
    assert(classify_target_path_error(child, errno) == ZygoteWaitResult::GONE);
    for (int error : {ENOENT, ESRCH, EPERM, EACCES}) {
        const auto result = run_child([child, error](int fd) {
            fail_namespace_entry(fd, child, error);
        });
        const char *stage = error == ENOENT || error == ESRCH ? "target_gone" : "setns";
        assert(!strcmp(result.stage, stage) && result.err == error && !result.namespace_dirty);
    }
    printf("PASS mount transaction: safe=%dms dirty=%dms delayed success=%dms\n",
           clean.elapsed_ms, dirty.elapsed_ms, good.elapsed_ms);
}
