// NDK shell 夹具。不执行真实 chown，不挂载。编译参数同 prepare_directory_test.cpp。
#include <cassert>
#include <cerrno>
#include <cstdio>
#include <cstring>
#include <fcntl.h>
#include <filesystem>
#include <set>
#include <string>
#include <sys/stat.h>
#include <unistd.h>
#include "android-base/stringprintf.cpp"
#include "logging.h"

namespace fs = std::filesystem;
static std::string base;
static std::set<std::string> writes, errors;
static bool replace_parent;
static std::string path_for(int fd) {
    std::string path(PATH_MAX, ' ');
    const auto n = readlink(("/proc/self/fd/" + std::to_string(fd)).c_str(), path.data(), path.size());
    assert(n > 0 && n < PATH_MAX);
    path.resize(n);
    return path;
}

static int observe_owner(int fd, const char *name, uid_t uid, gid_t gid, int flags) {
    assert(!*name && flags == AT_EMPTY_PATH && uid == 10042 && gid == 1078);
    const auto path = path_for(fd);
    assert(path.starts_with(base + "/"));
    const auto relative = path.substr(base.size() + 1);
    assert(writes.insert(relative).second);
    if (relative == "pkg/denied") {
        errno = EPERM;
        return -1;
    }
    return 0;
}

static FILE *fake_info(const char *path, const char *mode) {
    int fd = -1;
    assert(sscanf(path, "/proc/self/fdinfo/%d", &fd) == 1);
    const auto item = path_for(fd);
    if (item == base + "/pkg/unreadable") {
        errno = EACCES;
        return nullptr;
    }
    if (item == base + "/pkg/mounted" || item == base + "/mountroot") {
        return fopen("different-mount", mode);
    }
    if (replace_parent && item == base + "/pkg/moving/child") {
        assert(rename("pkg/moving", "outside/moved") == 0);
        replace_parent = false;
    }
    return fopen(path, mode);
}

static int race_entry(int parent, const char *name, struct stat *s, int flags) {
    assert(flags == AT_SYMLINK_NOFOLLOW);
    const int result = fstatat(parent, name, s, flags);
    if (!result && !strcmp(name, "alias")) s->st_nlink = 2;
    if (!result && !strcmp(name, "pipe")) s->st_mode = S_IFIFO | 0600;
    if (!result && !strcmp(name, "replaced")) {
        assert(rename("pkg/replaced", "outside/original") == 0);
        assert(mkdir("pkg/replaced", 0700) == 0);
    }
    return result;
}

static void report(const char *, uid_t, const char *stage, int error, const char *path) {
    assert(error != 0);
    errors.emplace(std::string(stage) + ":" + std::string(path).substr(base.size() + 1));
}
static void report(const char *, uid_t uid, int error, const char *path) {
    report("", uid, "root", error, path);
}
static void report(const char *, int, int) { assert(false); }

#undef LOGW
#define LOGW(...) report(__VA_ARGS__)
#define fopen fake_info
#define fstatat race_entry
#define fchownat observe_owner
#include "../../main/cpp/FileUtils.cpp"
#undef fchownat
#undef fstatat
#undef fopen

static void file(const char *path) {
    int fd = open(path, O_WRONLY | O_CREAT | O_EXCL, 0600);
    assert(fd >= 0 && close(fd) == 0);
}

int main() {
    assert(geteuid() == 2000);
    constexpr int uid = 1010042;
    const std::string data = "/storage/emulated/10/Android/data/";
    assert(FileUtils::valid_owner_root(data + "org.test_app", uid));
    assert(!FileUtils::valid_owner_root(data + "org.test_app", 10042));
    assert(!FileUtils::valid_owner_root(data + "org.test_app", -1));
    assert(!FileUtils::valid_owner_root("/storage/emulated/10/Android/obb/org.test_app", uid));
    for (auto bad : {"", ".", "..", "/pkg", "pkg/child", "../pkg", "pkg/", "a//b", "a..b"}) {
        assert(!FileUtils::valid_owner_root(data + bad, uid));
    }
    char tmp[] = "/data/local/tmp/mc-owner-XXXXXX";
    assert(mkdtemp(tmp) && chdir(tmp) == 0);
    base = tmp;
    fprintf(stderr, "owner test root=%s%c", tmp, 10);
    for (auto dir : {"outside", "pkg", "pkg/moving", "pkg/ok", "pkg/mounted", "pkg/replaced",
                     "pkg/unreadable", "mountroot"}) assert(mkdir(dir, 0700) == 0);
    for (auto name : {"outside/untouched", "pkg/alias", "pkg/ok/file", "pkg/mounted/file",
                      "pkg/unreadable/file", "pkg/moving/child", "pkg/denied", "mountroot/file"}) file(name);
    assert(symlink("../outside", "pkg/link") == 0);
    assert(symlink("outside", "linked") == 0);
    file("pkg/pipe"); // shell SELinux 禁止创建 FIFO，类型由 race_entry 注入。
    FILE *fake = fopen("different-mount", "we");
    assert(fake && fprintf(fake, "mnt_id: 2147483647%c", 10) > 0 && fclose(fake) == 0);
    const auto run = [](const char *path) { FileUtils::repair_owner(base + '/' + path, 10042, 1078); };
    run("missing");
    run("linked/untouched");
    run("linked");
    run("mountroot");
    assert(writes.empty());
    replace_parent = true;
    run("pkg");
    assert(!replace_parent);
    assert(writes == std::set<std::string>({"pkg", "pkg/ok", "pkg/ok/file", "pkg/denied"}));
    for (auto error : {"root:linked/untouched", "type:linked", "mount:mountroot", "type:pkg/link",
                       "type:pkg/pipe", "links:pkg/alias", "identity:pkg/replaced", "mount:pkg/mounted",
                       "mount:pkg/unreadable", "chown:pkg/denied", "location:pkg/moving",
                       "location:pkg/moving/child"}) assert(errors.count(error));
    assert(chdir("/") == 0 && fs::remove_all(base) > 0);
    puts("owner_repair_test passed");
}
