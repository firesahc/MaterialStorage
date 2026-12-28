// Android Root 独立夹具。目标仅为本测试进程新建的私有挂载命名空间。
// clang++ --target=aarch64-linux-android26 -std=gnu++20 -ffunction-sections -fdata-sections
// -Iapp/src/main/cpp/include -static-libstdc++ -Wl,--gc-sections
// app/src/test/cpp/mount_namespace_test.cpp -llog -o mount_namespace_test
#include <cerrno>
#include <cstdio>
#include <cstdlib>
#include <cstring>
#include <memory>
#include <sched.h>
#include <string>
#include <sys/mount.h>
#include <sys/stat.h>
#include <unistd.h>
#include "android-base/stringprintf.cpp"

namespace {
    char root[] = "/data/local/tmp/mc-ns-XXXXXX";
    bool isolated;

    // 即便生产实现以后出现硬编码路径，也只允许在本次独占目录内操作。
    bool inside(const char *path) {
        constexpr auto length = sizeof(root) - 1;
        return isolated && path && !strncmp(path, root, length) && path[length] == '/' &&
               !strstr(path, "/..") && !strstr(path, "//");
    }

    int fixture_mount(const char *source, const char *target, const char *type,
                      unsigned long flags, const void *data) {
        if (!inside(source) || !inside(target) || flags != (MS_BIND | MS_REC)) {
            errno = EPERM;
            return -1;
        }
        return mount(source, target, type, flags, data);
    }

    int fixture_umount(const char *target, int flags) {
        if (!inside(target)) {
            errno = EPERM;
            return -1;
        }
        return umount2(target, flags);
    }
}

#define mount fixture_mount
#define umount2 fixture_umount
#include "../../main/cpp/Mount.cpp"
#undef umount2
#undef mount

namespace {
    std::string dir(const char *suffix) { return std::string(root) + suffix; }

    constexpr const char *directories[] = {"/view", "/user", "/user/target", "/a", "/b"};
    int created;
    bool cleanupFailed;

    void cleanup() {
        if (!isolated) return;
        if (created && fixture_umount(dir("/view").c_str(), MNT_DETACH | UMOUNT_NOFOLLOW) < 0 &&
            errno != EINVAL && errno != ENOENT) cleanupFailed = true;
        while (created) {
            if (rmdir(dir(directories[--created]).c_str()) < 0) cleanupFailed = true;
        }
        if (rmdir(root) < 0) cleanupFailed = true;
        isolated = false;
        if (cleanupFailed) fprintf(stderr, "cleanup incomplete: %s\n", root);
    }

    void check(bool ok, const char *label) {
        if (!ok) {
            fprintf(stderr, "failed: %s errno=%d\n", label, errno);
            exit(1);
        }
    }

    struct stat inspect(const std::string &path) {
        struct stat s{};
        check(stat(path.c_str(), &s) == 0, path.c_str());
        return s;
    }

    bool same(const struct stat &a, const struct stat &b) {
        return a.st_dev == b.st_dev && a.st_ino == b.st_ino;
    }

    std::unique_ptr<char[]> path(const char *suffix) {
        const auto s = dir(suffix);
        auto copy = std::make_unique<char[]>(s.size() + 1);
        memcpy(copy.get(), s.c_str(), s.size() + 1);
        return copy;
    }

    MountStatus run(const Mount::MountPaths &paths, const Mount::PreparedRule *rules, int count) {
        const pid_t target = getpid();
        const uid_t uid = getuid();
        unsigned long long start;
        check(read_target_identity(target, uid, &start), "self identity");
        int sv[2];
        check(socketpair(AF_UNIX, SOCK_SEQPACKET | SOCK_CLOEXEC, 0, sv) == 0, "socketpair");
        const pid_t child = sys_fork();
        check(child >= 0, "fork");
        if (!child) {
            sys_close(sv[0]);
            Mount::execute_mount_child(sv[1], target, uid, start, false, false, paths, rules, count);
        }
        close(sv[1]);
        auto result = await_mount_result(sv[0], child);
        printf("count=%d stage=%s errno=%d index=%d dirty=%d signal=%d\n", count, result.stage,
               result.err, result.index, result.namespace_dirty, result.child_signal);
        check(!result.child_signal && !result.namespace_dirty, "transaction safety");
        return result;
    }
}

int main() {
    check(getuid() == 0 && geteuid() == 0, "requires root");
    const auto original = inspect("/proc/self/ns/mnt");
    check(unshare(CLONE_NEWNS) == 0, "unshare");
    const auto own = inspect("/proc/self/ns/mnt");
    check(!same(own, original), "namespace unchanged");
    check(mount(nullptr, "/", nullptr, MS_REC | MS_PRIVATE, nullptr) == 0, "private propagation");
    check(mkdtemp(root) != nullptr, "mkdtemp");
    isolated = true;
    check(atexit(cleanup) == 0, "atexit");
    for (const auto suffix : directories) {
        check(mkdir(dir(suffix).c_str(), 0700) == 0, suffix);
        ++created;
    }
    Mount::MountPaths paths{};
    paths.namespace_path = "/proc/" + std::to_string(getpid()) + "/ns/mnt";
    paths.storage = dir("/view");
    paths.userSource = dir("/user");
    paths.androidDataFuseDir = dir("/unused");
    check(same(own, inspect(paths.namespace_path)), "target namespace");
    const auto target = dir("/view/target");
    const auto baseline = inspect(dir("/user/target"));
    const auto a = inspect(dir("/a"));
    const auto b = inspect(dir("/b"));
    check(!same(a, b) && !same(a, baseline) && !same(b, baseline), "fixture inodes");
    Mount::PreparedRule rules[] = {
        {path("/a"), path("/view/target")}, {path("/b"), path("/view/target")},
        {path("/a"), path("/view/target")}, {path("/missing"), path("/view/target")},
    };
    check(run(paths, rules, 2).ok == 0 && same(inspect(target), b), "ordered A B");
    check(run(paths, rules, 3).ok == 0 && same(inspect(target), a), "ordered A B A");
    check(run(paths, nullptr, 0).ok == 0 && same(inspect(target), baseline), "empty reset");
    const auto failed = run(paths, rules, 4);
    check(failed.ok == -1 && !strcmp(failed.stage, "mount_rule") && failed.index == 3 &&
          failed.err == ENOENT && same(inspect(target), baseline), "failure rollback");
    check(same(own, inspect("/proc/self/ns/mnt")), "same private namespace");
    cleanup();
    check(!cleanupFailed, "cleanup");
    puts("mount_namespace_test passed");
}
