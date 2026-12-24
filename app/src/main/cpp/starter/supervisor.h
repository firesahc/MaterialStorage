#pragma once

#include <cerrno>
#include <csignal>
#include <cstdio>
#include <cstdlib>
#include <cstring>
#include <fcntl.h>
#include <sys/file.h>
#include <sys/prctl.h>
#include <sys/stat.h>
#include <sys/wait.h>
#include <time.h>
#include <unistd.h>

namespace supervisor {
constexpr int token_size = 32;

inline bool valid_token(const char *token) {
    return token && strlen(token) == token_size &&
           strspn(token, "0123456789abcdef") == token_size;
}

inline int open_regular(const char *name) {
    int fd = open(name, O_RDONLY | O_NOFOLLOW | O_CLOEXEC | O_NONBLOCK);
    if (fd < 0) return -1;
    struct stat st{};
    if (fstat(fd, &st) || !S_ISREG(st.st_mode) || st.st_nlink != 1) {
        close(fd);
        errno = EINVAL;
        return -1;
    }
    return fd;
}

// flock 串行化多个守护进程，POSIX 读锁供 App FileChannel.tryLock() 探测。
// 进程锁不跨 fork，必须由最终常驻进程取得。
inline int acquire(const char *path) {
    int fd = open_regular(path);
    if (fd < 0) return -1;
    struct flock lock{};
    lock.l_type = F_RDLCK;
    lock.l_whence = SEEK_SET;
    if (flock(fd, LOCK_EX | LOCK_NB) || fcntl(fd, F_SETLK, &lock)) {
        const int error = errno;
        close(fd);
        errno = error;
        return -1;
    }
    return fd;
}

inline bool matches(int fd, const char *expected) {
    if (fd < 0) return false;
    char text[64];
    ssize_t n;
    do {
        n = read(fd, text, sizeof(text));
    } while (n < 0 && errno == EINTR);
    return n == static_cast<ssize_t>(strlen(expected)) && !memcmp(text, expected, n);
}

inline bool same_file(int a, int b) {
    struct stat first{}, second{};
    return a >= 0 && b >= 0 && !fstat(a, &first) && !fstat(b, &second) &&
           first.st_dev == second.st_dev && first.st_ino == second.st_ino;
}

struct Control {
    const char *path;
    const char *lock_path;
    const char *restart_path;
    const char *token;
    int lock;

    bool current() const {
        struct stat held{}, named{};
        if (fstat(lock, &held) || lstat(lock_path, &named) ||
            held.st_dev != named.st_dev || held.st_ino != named.st_ino) return false;
        const int fd = open_regular(path);
        const bool active = matches(fd, token);
        if (fd >= 0) close(fd);
        return active;
    }

    bool restart(pid_t child, int previous) const {
        const int fd = open_regular(restart_path);
        if (fd < 0) return false;
        char expected[64];
        snprintf(expected, sizeof(expected), "%s:%d", token, child);
        // App 原子替换请求。上一代的文件即使 PID 被复用也绝不能再次消费。
        const bool requested = !same_file(fd, previous) && matches(fd, expected);
        close(fd);
        return requested;
    }
};

inline long long now_ms() {
    timespec ts{};
    clock_gettime(CLOCK_MONOTONIC, &ts);
    return ts.tv_sec * 1000LL + ts.tv_nsec / 1000000;
}

inline bool pause_while_current(const Control &control, int delay_ms) {
    const auto end = now_ms() + delay_ms;
    do {
        if (!control.current()) return false;
        usleep(200000);
    } while (now_ms() < end);
    return control.current();
}

struct RetryBudget {
    int count = 0;
    int next(long long lifetime_ms) {
        if (lifetime_ms >= 60000) count = 0;
        if (count >= 5) return -1;
        return 1000 << count++;
    }
};

// waitpid 只等待 fork 返回的直接子进程。未回收前其 PID 无法复用。
inline int monitor(const Control &control, pid_t child, int previous) {
    long long stop_at = -1;
    int stage = 0;
    while (true) {
        int status = 0;
        const pid_t result = waitpid(child, &status, WNOHANG);
        if (result == child) {
            LOGI("child=%d exit=%d signal=%d stopStage=%d", child,
                 WIFEXITED(status) ? WEXITSTATUS(status) : -1,
                 WIFSIGNALED(status) ? WTERMSIG(status) : 0, stage);
            return stage;
        }
        if (result < 0) {
            if (errno == EINTR) continue;
            LOGE("waitpid(%d) failed: %s", child, strerror(errno));
            return -1;
        }
        const auto now = now_ms();
        if (!stage && (!control.current() || control.restart(child, previous))) {
            // 给 App 已发出的 Binder exit 留出同步回收资源的时间。
            stage = 1;
            stop_at = now + 2000;
            LOGI("child=%d graceful exit requested", child);
        } else if (stage == 1 && now >= stop_at) {
            kill(child, SIGTERM);
            stage = 2;
            stop_at = now + 1000;
        } else if (stage == 2 && now >= stop_at) {
            kill(child, SIGKILL);
            stage = 3;
        }
        usleep(250000);
    }
}

using StartChild = void (*)(const char *apk);
inline int run(const Control &control, const char *apk, StartChild start) {
    signal(SIGCHLD, SIG_DFL);
    RetryBudget budget;
    const auto parent = getpid();
    while (control.current()) {
        const int previous = open_regular(control.restart_path);
        const auto started = now_ms();
        const pid_t child = fork();
        if (!child) {
            if (prctl(PR_SET_PDEATHSIG, SIGKILL) || getppid() != parent ||
                !control.current() || setenv("MC_SUPERVISOR_TOKEN", control.token, 1)) _exit(125);
            close(control.lock);
            if (previous >= 0) close(previous);
            start(apk);
            _exit(126);
        }
        if (child < 0) {
            LOGE("fork failed: %s", strerror(errno));
        } else {
            LOGI("supervisor=%d child=%d started", parent, child);
        }
        const int stage = child < 0 ? 0 : monitor(control, child, previous);
        if (previous >= 0) close(previous);
        if (stage < 0) return 1;
        if (!control.current()) break;
        const int delay = budget.next(now_ms() - started);
        if (delay < 0) {
            LOGE("child retry budget exhausted");
            return 1;
        }
        LOGW("child restart delayMs=%d", delay);
        if (!pause_while_current(control, delay)) break;
    }
    LOGI("supervisor=%d stopped", parent);
    return 0;
}
} // namespace supervisor
