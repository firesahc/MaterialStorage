// 引入 mount_namespace_test.cpp 中的路径白名单及真实事务入口，不引入单进程 main。
#include "fixture.inc"

namespace {
struct Worker {
    int socket = -1;
    pid_t pid = -1;
    struct stat ns{};
};
Worker workers[2];

void send_packet(int socket, const void *value, size_t length) {
    check(send(socket, value, length, MSG_NOSIGNAL) == length, "send");
}

[[noreturn]] void worker(int socket) {
    const auto before = inspect("/proc/self/ns/mnt");
    check(unshare(CLONE_NEWNS) == 0, "unshare");
    const auto ns = inspect("/proc/self/ns/mnt");
    check(!same(ns, before), "namespace unchanged");
    check(mount(nullptr, "/", nullptr, MS_REC | MS_PRIVATE, nullptr) == 0, "private propagation");
    isolated = true;
    Mount::MountPaths paths{};
    paths.namespace_path = "/proc/" + std::to_string(getpid()) + "/ns/mnt";
    paths.storage = dir("/view");
    paths.userSource = dir("/user");
    paths.androidDataFuseDir = dir("/unused");
    send_packet(socket, &ns, sizeof(ns));
    char cmd;
    while (TEMP_FAILURE_RETRY(recv(socket, &cmd, 1, 0)) == 1) {
        check(same(inspect(paths.namespace_path), ns), "worker namespace changed");
        if (cmd != '?') {
            check(cmd == '-' || cmd == 'A' || cmd == 'B' || cmd == '!', "bad command");
            const char *source = cmd == 'A' ? "/a" : cmd == 'B' ? "/b" : "/missing";
            Mount::PreparedRule rule{path(source), path("/view/target")};
            const auto status = run(paths, &rule, cmd == '-' ? 0 : 1);
            if (cmd == '!') {
                check(status.ok == -1 && !strcmp(status.stage, "mount_rule") &&
                      status.index == 0 && status.err == ENOENT, "expected rollback");
            } else {
                check(status.ok == 0, "unexpected mount failure");
            }
        }
        const auto view = inspect(dir("/view/target"));
        send_packet(socket, &view, sizeof(view));
    }
    _exit(0);
}

struct stat receive(Worker &w) {
    struct stat data{};
    pollfd event{w.socket, POLLIN, 0};
    check(TEMP_FAILURE_RETRY(poll(&event, 1, 35000)) == 1 &&
          TEMP_FAILURE_RETRY(recv(w.socket, &data, sizeof(data), 0)) == sizeof(data), "worker reply");
    return data;
}

void launch(Worker &w) {
    int ends[2];
    check(socketpair(AF_UNIX, SOCK_SEQPACKET | SOCK_CLOEXEC, 0, ends) == 0, "worker socket");
    const auto pid = fork();
    check(pid >= 0, "fork worker");
    if (!pid) {
        close(ends[0]);
        for (auto &old : workers) if (old.socket >= 0) close(old.socket);
        worker(ends[1]);
    }
    close(ends[1]);
    w.socket = ends[0];
    w.pid = pid;
    w.ns = receive(w);
}

void finish() {
    for (auto &w : workers) {
        if (w.pid <= 0) continue;
        close(w.socket);
        int status = 0;
        if (TEMP_FAILURE_RETRY(waitpid(w.pid, &status, 0)) != w.pid ||
            !WIFEXITED(status) || WEXITSTATUS(status)) cleanupFailed = true;
        w.pid = -1;
    }
    // 协调进程从不执行挂载，仅在所有子进程退出后删除本次独占创建的空目录。
    while (created) {
        if (rmdir(dir(directories[--created]).c_str()) < 0) cleanupFailed = true;
    }
    if (*root && rmdir(root) < 0) cleanupFailed = true;
    *root = 0;
}

void verify(Worker &w, char command, char expected) {
    send_packet(w.socket, &command, 1);
    auto observed = receive(w);
    auto source = inspect(dir(expected == 'A' ? "/a" : expected == 'B' ? "/b" : "/user/target"));
    check(same(observed, source), "wrong worker view");
    check(same(inspect("/proc/" + std::to_string(w.pid) + "/ns/mnt"), w.ns), "namespace changed");
}

void step(const char *name, int index, char cmd, char a, char b) {
    verify(workers[index], cmd, index ? b : a);
    // 在该事务返回后重新采样两个常驻进程，包含本轮未修改的进程。
    verify(workers[0], '?', a);
    verify(workers[1], '?', b);
    check(access(dir("/view/target").c_str(), F_OK) == -1 && errno == ENOENT, "mount escaped");
    printf("%s worker=%d views=%c,%c\n", name, index, a, b);
}
}  // namespace

int main() {
    check(getuid() == 0 && geteuid() == 0, "requires root");
    setbuf(stdout, nullptr);
    check(mkdtemp(root) != nullptr, "mkdtemp");
    const pid_t owner = getpid();
    static pid_t coordinator = owner;
    check(atexit([] { if (getpid() == coordinator) finish(); }) == 0, "atexit");
    for (auto suffix : directories) {
        check(mkdir(dir(suffix).c_str(), 0700) == 0, suffix);
        ++created;
    }
    launch(workers[0]);
    launch(workers[1]);
    check(!same(workers[0].ns, workers[1].ns), "identical namespaces");
    printf("workers=%d,%d namespaces=%llu,%llu\n", workers[0].pid, workers[1].pid,
           (unsigned long long)workers[0].ns.st_ino, (unsigned long long)workers[1].ns.st_ino);
    verify(workers[0], '-', '-');
    verify(workers[1], '-', '-');
    step("forward", 0, 'A', 'A', '-');
    step("forward", 1, 'A', 'A', 'A');
    step("reverse-switch", 1, 'B', 'A', 'B');
    step("reverse-switch", 0, 'B', 'B', 'B');
    step("single", 0, 'B', 'B', 'B');
    step("partial", 0, 'A', 'A', 'B');
    step("rollback", 1, '!', 'A', '-');
    step("retry", 1, 'A', 'A', 'A');
    step("remove", 1, '-', 'A', '-');
    step("remove", 0, '-', '-', '-');
    finish();
    check(!cleanupFailed, "cleanup");
    puts("PASS mount pair");
}
