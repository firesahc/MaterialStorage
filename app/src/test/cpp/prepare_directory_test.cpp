// Android NDK 独立测试，需要 Root。只在 /data/local/tmp 的随机子目录内创建夹具。
// clang++ --target=aarch64-linux-android26 -std=gnu++20 -ffunction-sections -fdata-sections
// -Iapp/src/main/cpp/include -Iapp/src/main/cpp/external/abseil-cpp -static-libstdc++
// -Wl,--gc-sections app/src/test/cpp/prepare_directory_test.cpp -llog -o prepare_directory_test
#include <cassert>
#include <cerrno>
#include <cstring>
#include <fcntl.h>
#include <sys/stat.h>
#include <unistd.h>
#include "android-base/stringprintf.cpp"

static int changed;
static bool deny_owner;
static int observe_chown(int fd, uid_t uid, gid_t gid) {
    ++changed;
    if (!deny_owner) return fchown(fd, uid, gid);
    errno = EPERM;
    return -1;
}

static int observe_chmod(int fd, mode_t mode) {
    ++changed;
    return fchmod(fd, mode);
}

static int race_mkdir(int parent, const char *name, mode_t mode) {
    if (strcmp(name, "blocked") == 0) {
        errno = EACCES;
        return -1;
    }
    if (strcmp(name, "concurrent") == 0) {
        assert(mkdirat(parent, name, 0700) == 0);
        errno = EEXIST;
        return -1;
    }
    return mkdirat(parent, name, mode);
}

static int race_stat(int parent, const char *name, struct stat *s, int flags) {
    const auto result = fstatat(parent, name, s, flags);
    if (result == 0 && strcmp(name, "replaced") == 0) {
        assert(renameat(parent, name, parent, "original") == 0);
        assert(mkdirat(parent, name, 0700) == 0);
    }
    return result;
}

#define fstatat race_stat
#define mkdirat race_mkdir
#define fchown observe_chown
#define fchmod observe_chmod
#include "../../main/cpp/FileUtils.cpp"
#undef fchmod
#undef fchown
#undef mkdirat
#undef fstatat

static struct stat metadata(const char *path) {
    struct stat s{};
    assert(lstat(path, &s) == 0);
    return s;
}

int main() {
    assert(geteuid() == 0);
    umask(0);
    char root[] = "/data/local/tmp/mc-prep-XXXXXX";
    assert(mkdtemp(root) && chdir(root) == 0);
    constexpr uid_t app = 1012345;
    const auto prepare = [&](const char *path) {
        return FileUtils::prepare_dir(root, path, app, false);
    };
    assert(mkdir("existing", 0701) == 0);
    const auto before = metadata("existing");
    assert(prepare("") && prepare("existing") && prepare("concurrent"));
    assert((metadata("concurrent").st_mode & 07777) == 0700);
    assert(changed == 0);
    assert(symlink("existing", "link") == 0);
    assert(!prepare("link") && !prepare("link/leaf"));
    assert(access("existing/leaf", F_OK) == -1 && errno == ENOENT);
    assert(mkfifo("fifo", 0600) == 0);
    assert(!prepare("fifo") && !prepare("fifo/leaf"));
    assert(!prepare("blocked/leaf") && errno == EACCES);
    assert(!prepare("replaced") && errno == ESTALE);
    assert((metadata("replaced").st_mode & 07777) == 0700);
    assert(!prepare("../escape"));
    std::string volume, relative;
    const auto project = [&](const char *path) {
        return FileUtils::storage_paths(path, app, false, volume, relative);
    };
    assert(!project("/storage/emulated/0") && !project("/storage/emulated"));
    assert(!project("/storage/emulated/10/../0") && !project("/storage/self/primary"));
    assert(!project("/storage/emulated/10/bad//leaf"));
    assert(project("/storage/emulated/10/Android/obb"));
    assert(volume == "/mnt/user/10/emulated/10" && relative == "Android/obb");
    assert(project("/storage/ABCD-1234"));
    assert(volume == "/mnt/user/10/ABCD-1234" && relative.empty());
    assert(project("/storage/ABCD-1234/Pictures/leaf"));
    assert(volume == "/mnt/user/10/ABCD-1234" && relative == "Pictures/leaf");
    assert(changed == 0);

    assert(prepare("existing/parent/child"));
    assert(prepare("existing/parent/child"));
    assert(changed == 4);
    const auto after = metadata("existing");
    assert(before.st_ino == after.st_ino && before.st_uid == after.st_uid &&
           before.st_gid == after.st_gid && before.st_mode == after.st_mode);
    const auto child = metadata("existing/parent/child");
    assert(child.st_uid == AID_MEDIA_RW && child.st_gid == AID_MEDIA_RW &&
           (child.st_mode & 07777) == 02771);
    assert(prepare("Android/data/pkg") && prepare("Android/obb/pkg"));
    assert(metadata("Android/data").st_uid == AID_MEDIA_RW);
    assert(metadata("Android/data/pkg").st_uid == app);
    assert(metadata("Android/data/pkg").st_gid == AID_EXT_DATA_RW);
    assert(metadata("Android/obb/pkg").st_gid == AID_EXT_OBB_RW);
    deny_owner = true;
    assert(!prepare("denied/leaf"));
    assert(access("denied/leaf", F_OK) == -1 && errno == ENOENT);

    assert(unlink("link") == 0 && unlink("fifo") == 0);
    for (auto path : {"existing/parent/child", "existing/parent", "existing", "concurrent",
                      "Android/data/pkg", "Android/data", "Android/obb/pkg", "Android/obb",
                      "Android", "denied", "original", "replaced"}) assert(rmdir(path) == 0);
    assert(chdir("/") == 0 && rmdir(root) == 0);
    puts("prepare_directory_test passed");
}
