#include <cstdio>
#include <cstdlib>
#include <unistd.h>
#include <cstring>
#include <sys/system_properties.h>
#include <cerrno>
#include "android.h"
#include "misc.h"
#include "selinux.h"
#include "cgroup.h"
#include "logging.h"

#ifdef DEBUG
#define JAVA_DEBUGGABLE
#endif

#undef LOG_TAG
#define LOG_TAG "starter"
#include "supervisor.h"

#define perrorf(...) fprintf(stderr, __VA_ARGS__)

#define PACKAGE_NAME "me.gm.cleaner"
#define SERVER_NAME "cleaner_server"
#define SERVER_CLASS_PATH "me.gm.cleaner.runtime.server.CleanerServerLoader"
#define FAILURE_PREFIX "Failure:"

/// 失败信息双通道输出：
/// - stderr：app 侧 launcher 只读这个通道，用于把启动失败原因带回客户端；
/// - logcat：诊断包（DiagnosticArchive）以 logcat 为证据源。
/// 两者都要写：daemon(false, false) 会把 stdin/stdout/stderr 一并重定向到 /dev/null，
/// daemon 之后的失败只剩 logcat 这一条证据链。
#define report_failure(...) do { \
    fprintf(stderr, __VA_ARGS__); \
    fflush(stderr); \
    LOGE(__VA_ARGS__); \
} while (0)

static void run_server(const char *dex_path, const char *main_class, const char *process_name) {
    if (setenv("CLASSPATH", dex_path, true)) {
        const int saved_errno = errno;
        report_failure("%s Can't set CLASSPATH: %s\n", FAILURE_PREFIX, strerror(saved_errno));
        exit(1);
    }

#define ARG(v) char **v = nullptr; \
    char buf_##v[PATH_MAX]; \
    size_t v_size = 0; \
    uintptr_t v_current = 0;
#define ARG_PUSH(v, arg) v_size += sizeof(char *); \
if (v == nullptr) { \
    v = (char **) malloc(v_size); \
} else { \
    v = (char **) realloc(v, v_size);\
} \
v_current = (uintptr_t) v + v_size - sizeof(char *); \
*((char **) v_current) = arg ? strdup(arg) : nullptr;

#define ARG_END(v) ARG_PUSH(v, nullptr)

#define ARG_PUSH_FMT(v, fmt, ...) snprintf(buf_##v, PATH_MAX, fmt, __VA_ARGS__); \
    ARG_PUSH(v, buf_##v)

#ifdef JAVA_DEBUGGABLE
#define ARG_PUSH_DEBUG_ONLY(v, arg) ARG_PUSH(v, arg)
#define ARG_PUSH_DEBUG_VM_PARAMS(v) \
    if (android::GetApiLevel() >= 30) { \
        ARG_PUSH(v, "-Xcompiler-option"); \
        ARG_PUSH(v, "--debuggable"); \
        ARG_PUSH(v, "-XjdwpProvider:adbconnection"); \
        ARG_PUSH(v, "-XjdwpOptions:suspend=n,server=y"); \
    } else if (android::GetApiLevel() >= 28) { \
        ARG_PUSH(v, "-Xcompiler-option"); \
        ARG_PUSH(v, "--debuggable"); \
        ARG_PUSH(v, "-XjdwpProvider:internal"); \
        ARG_PUSH(v, "-XjdwpOptions:transport=dt_android_adb,suspend=n,server=y"); \
    } else { \
        ARG_PUSH(v, "-Xcompiler-option"); \
        ARG_PUSH(v, "--debuggable"); \
        ARG_PUSH(v, "-agentlib:jdwp=transport=dt_android_adb,suspend=n,server=y"); \
    }
#else
#define ARG_PUSH_DEBUG_VM_PARAMS(v)
#define ARG_PUSH_DEBUG_ONLY(v, arg)
#endif

    ARG(argv)
    ARG_PUSH(argv, "/system/bin/app_process")
    ARG_PUSH_FMT(argv, "-Djava.class.path=%s", dex_path)
    ARG_PUSH_DEBUG_VM_PARAMS(argv)
    ARG_PUSH(argv, "/system/bin")
    ARG_PUSH_FMT(argv, "--nice-name=%s", process_name)
    ARG_PUSH(argv, main_class)
    ARG_PUSH_DEBUG_ONLY(argv, "--debug")
    ARG_END(argv)

    if (execvp((const char *) argv[0], argv)) {
        const int saved_errno = errno;
        report_failure("%s Can't exec %s: %s\n", FAILURE_PREFIX, (const char *) argv[0],
                       strerror(saved_errno));
        exit(1);
    }
}

#define CONTROL "/data/user_de/0/" PACKAGE_NAME "/files/mc_supervisor"

static bool legacy_server_present() {
    static bool found;
    found = false;
    foreach_proc([](pid_t pid) {
        if (found || pid == getpid()) return;
        char path[64], name[sizeof(SERVER_NAME)]{};
        snprintf(path, sizeof(path), "/proc/%d/cmdline", pid);
        const int fd = open(path, O_RDONLY | O_CLOEXEC);
        if (fd < 0) return;
        const auto n = read(fd, name, sizeof(name));
        close(fd);
        if (n == sizeof(name) && !memcmp(SERVER_NAME, name, sizeof(name))) {
            LOGW("existing cleaner_server pid=%d, refusing duplicate", pid);
            found = true;
        }
    });
    return found;
}

// 父进程直到锁和 token 已经验证才向启动方报告成功。常驻进程不持有 shell 管道。
static int start_supervisor(const char *apk, const char *token) {
    int ready[2];
    if (pipe2(ready, O_CLOEXEC)) return 1;
    const pid_t pid = fork();
    if (pid < 0) return 1;
    if (pid > 0) {
        close(ready[1]);
        char ack;
        const bool ok = TEMP_FAILURE_RETRY(read(ready[0], &ack, 1)) == 1 && ack == '1';
        close(ready[0]);
        if (!ok) report_failure("%s Supervisor did not acquire ownership\n", FAILURE_PREFIX);
        return ok ? 0 : 1;
    }
    close(ready[0]);
    if (setsid() < 0 || chdir("/") != 0) return 1;
    const int lock = supervisor::acquire(CONTROL ".lock");
    if (lock < 0) {
        report_failure("%s Supervisor lock: %s\n", FAILURE_PREFIX, strerror(errno));
        return 1;
    }
    const supervisor::Control control{CONTROL, CONTROL ".lock", CONTROL ".restart", token, lock};
    if (!control.current() || legacy_server_present()) return 1;
    const int null_fd = open("/dev/null", O_RDWR | O_CLOEXEC);
    if (null_fd < 0) return 1;
    for (int i = 0; i <= 2; ++i) {
        if (dup2(null_fd, i) < 0) return 1;
    }
    if (null_fd > 2) close(null_fd);
    if (TEMP_FAILURE_RETRY(write(ready[1], "1", 1)) != 1) return 1;
    close(ready[1]);
    prctl(PR_SET_NAME, "mc_supervisor");
    return supervisor::run(control, apk, [](const char *path) {
        run_server(path, SERVER_CLASS_PATH, SERVER_NAME);
    });
}

static int switch_cgroup() {
    int s_cuid, s_cpid;
    int spid = getpid();

    if (cgroup::get_cgroup(spid, &s_cuid, &s_cpid) != 0) {
        return -1;
    }
#ifdef DEBUG
    fprintf(stderr, "info: cgroup is /uid_%d/pid_%d\n", s_cuid, s_cpid);
    fflush(stderr);
#endif
    if (cgroup::switch_cgroup(spid, -1, -1) != 0) {
        return -1;
    }
    if (cgroup::get_cgroup(spid, &s_cuid, &s_cpid) != 0) {
        return 0;
    }
    return -1;
}

int main(int argc, char **argv) {
    const char *apk_path = nullptr;
    const char *control = nullptr;
    char token[supervisor::token_size + 1]{};
    for (int i = 1; i < argc; ++i) {
        if (strncmp(argv[i], "--apk=", 6) == 0) {
            apk_path = argv[i] + 6;
        } else if (strncmp(argv[i], "--control=", 10) == 0) {
            control = argv[i] + 10;
        } else if (strncmp(argv[i], "--token=", 8) == 0 && supervisor::valid_token(argv[i] + 8)) {
            memcpy(token, argv[i] + 8, supervisor::token_size);
            memset(argv[i] + 8, 0, supervisor::token_size);
        } else {
            return 1;
        }
    }
    if (!apk_path || !control || strcmp(control, CONTROL) || !supervisor::valid_token(token)) {
        report_failure("%s Invalid supervisor arguments\n", FAILURE_PREFIX);
        return 1;
    }

    if (getuid() != 0) {
        report_failure("%s Can't access root\n", FAILURE_PREFIX);
        exit(1);
    }

    se::init();

    chown("/data/local/tmp/cleaner_starter", 2000, 2000);
    se::setfilecon("/data/local/tmp/cleaner_starter", "u:object_r:shell_data_file:s0");
    switch_cgroup();

    if (android::GetApiLevel() >= 29) {
        switch_mnt_ns(1);
    }

    if (access(apk_path, R_OK) != 0) {
        report_failure("%s Can't access %s\n", FAILURE_PREFIX, apk_path);
        exit(1);
    }

    return start_supervisor(apk_path, token);
}
