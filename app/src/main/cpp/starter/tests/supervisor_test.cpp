#include <cassert>
#include <cstdio>
#include <poll.h>
#define LOGI(...) fprintf(stderr, __VA_ARGS__), fprintf(stderr, "\n")
#define LOGW(...) LOGI(__VA_ARGS__)
#define LOGE(...) LOGI(__VA_ARGS__)
#include "../supervisor.h"

// 独立的非 Root 进程测试，所有文件在当前工作目录内新建的私有临时目录中。
static constexpr char token[] = "0123456789abcdef0123456789abcdef";
static constexpr char other[] = "0123456789abcdef0123456789abcdee";

static void publish(const char *file, const char *data) {
    const int fd = open("temp", O_WRONLY | O_CREAT | O_EXCL, 0600);
    assert(fd >= 0);
    assert(write(fd, data, strlen(data)) == static_cast<ssize_t>(strlen(data)));
    close(fd);
    assert(rename("temp", file) == 0);
}

static void fake_server(const char *) {
    if (strcmp(getenv("MC_SUPERVISOR_TOKEN"), token)) _exit(112);
    char pid[32];
    snprintf(pid, sizeof(pid), "%d", getpid());
    publish("child", pid);
    while (true) pause();
}

static int child_pid() {
    FILE *file = fopen("child", "r");
    if (!file) return -1;
    int pid;
    const int n = fscanf(file, "%d", &pid);
    fclose(file);
    return n == 1 ? pid : -1;
}

static int await_child(int previous = -1) {
    for (int i = 0; i < 120; ++i) {
        const int pid = child_pid();
        if (pid > 1 && pid != previous) return pid;
        usleep(100000);
    }
    assert(false);
    return -1;
}

static bool write_lock() {
    int fd = open("lock", O_RDWR);
    assert(fd >= 0);
    struct flock lock{};
    lock.l_type = F_WRLCK;
    lock.l_whence = SEEK_SET;
    bool success = fcntl(fd, F_SETLK, &lock) == 0;
    close(fd);
    return success;
}

static pid_t launch() {
    const pid_t pid = fork();
    assert(pid >= 0);
    if (pid) return pid;
    const int lock = supervisor::acquire("lock");
    assert(lock >= 0);
    supervisor::Control control{"ctrl", "lock", "request", token, lock};
    _exit(supervisor::run(control, "", fake_server));
}

int main() {
    alarm(35);
    char dir[] = "supervisor-test-XXXXXX";
    assert(mkdtemp(dir) && chdir(dir) == 0);
    assert(supervisor::valid_token(token));
    assert(!supervisor::valid_token("abc"));
    assert(!supervisor::valid_token("0123456789abcdeF0123456789abcdef"));
    supervisor::RetryBudget budget;
    for (int i = 0; i < 5; ++i) assert(budget.next(50) == (1000 << i));
    assert(budget.next(50) == -1);
    assert(budget.next(60000) == 1000);
    publish("lock", "");
    assert(symlink("lock", "link") == 0);
    assert(supervisor::acquire("link") < 0);
    publish("ctrl", token);
    const supervisor::Control sample{"ctrl", "lock", "request", token, -1};
    publish("request", "0123456789abcdef0123456789abcdef:123");
    const int old = supervisor::open_regular("request");
    assert(!sample.restart(123, old));
    publish("request", "0123456789abcdef0123456789abcdef:123");
    assert(sample.restart(123, old) && !sample.restart(124, old));
    close(old);
    const pid_t keeper = launch();
    const int first = await_child();
    assert(supervisor::acquire("lock") < 0);
    assert(!write_lock());
    char request[64];
    snprintf(request, sizeof(request), "%s:%d", other, first);
    publish("request", request);
    sleep(1);
    assert(child_pid() == first && kill(first, 0) == 0);
    snprintf(request, sizeof(request), "%s:%d", token, first);
    publish("request", request);
    const int second = await_child(first);
    assert(kill(first, 0) == -1 && errno == ESRCH);
    assert(!write_lock());
    sleep(1);
    assert(child_pid() == second && kill(second, SIGKILL) == 0);
    const int third = await_child(second);
    assert(!write_lock());
    publish("ctrl", other);
    int status;
    assert(waitpid(keeper, &status, 0) == keeper && WIFEXITED(status) && !WEXITSTATUS(status));
    assert(kill(third, 0) == -1 && errno == ESRCH);
    assert(write_lock());
    publish("ctrl", token);
    const pid_t next = launch();
    const int fourth = await_child(third);
    assert(unlink("ctrl") == 0);
    assert(waitpid(next, &status, 0) == next && WIFEXITED(status) && !WEXITSTATUS(status));
    assert(kill(fourth, 0) == -1 && errno == ESRCH);
    assert(write_lock());
    // 最后一个写端随假服务退出而关闭，避免依赖 init 何时回收孤儿僵尸进程。
    publish("ctrl", token);
    int lifetime[2];
    assert(pipe(lifetime) == 0);
    const pid_t final_keeper = launch();
    close(lifetime[1]);
    await_child(fourth);
    assert(kill(final_keeper, SIGKILL) == 0);
    assert(waitpid(final_keeper, &status, 0) == final_keeper && WIFSIGNALED(status));
    pollfd event{lifetime[0], POLLIN, 0};
    assert(poll(&event, 1, 3000) == 1 && (event.revents & POLLHUP));
    close(lifetime[0]);
    assert(write_lock());
    unlink("ctrl");
    unlink("lock");
    unlink("link");
    unlink("request");
    unlink("child");
    assert(chdir("..") == 0 && rmdir(dir) == 0);
    puts("isolated supervisor test passed");
}
