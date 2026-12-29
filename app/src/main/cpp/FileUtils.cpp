#include <cerrno>
#include <fcntl.h>
#include <linux/magic.h>
#include <sys/statfs.h>
#include <sys/stat.h>
#include <unistd.h>

#include "absl/strings/match.h"
#include "android-base/stringprintf.h"
#include "android-base/unique_fd.h"
#include "android_filesystem_config.h"
#include "fuse_policy.h"
#include "logging.h"
#include "FileUtils.h"

using android::base::StringPrintf;

namespace FileUtils {

    jint rm_dir(JNIEnv *env, jclass clazz, jstring jdir) {
        const char *dir = env->GetStringUTFChars(jdir, nullptr);
        const jint ret = rmdir(dir);
        env->ReleaseStringUTFChars(jdir, dir);
        return ret;
    }

    bool starts_with(const std::string &parent, const std::string &child) {
        return absl::EqualsIgnoreCase(child, parent) || absl::EqualsIgnoreCase(parent, "/") ||
               absl::StartsWithIgnoreCase(child, parent + '/');
    }

    namespace {
        // 内置 DefaultCloser 在以 API 26 编译时没有 Bionic close 分支。
        struct DirectoryCloser {
            static void Close(int fd) { ::close(fd); }
        };
        using DirectoryFd = android::base::unique_fd_impl<DirectoryCloser>;
        constexpr int kDirectory = O_DIRECTORY | O_CLOEXEC | O_NOFOLLOW;
        constexpr mode_t kMode = 02771;

        bool same_directory(const struct stat &entry, const struct stat &opened) {
            if (S_ISDIR(entry.st_mode) && entry.st_dev == opened.st_dev &&
                entry.st_ino == opened.st_ino) return true;
            errno = ESTALE;
            return false;
        }

        // 仅在 mkdirat 成功后调用。所有属性操作绑定到 fd，不再按路径修改。
        bool initialize_directory(int fd, const struct stat &created, uid_t uid, gid_t gid) {
            struct stat opened{};
            struct statfs fs{};
            if (TEMP_FAILURE_RETRY(fstat(fd, &opened)) != 0 || !same_directory(created, opened) ||
                TEMP_FAILURE_RETRY(fstatfs(fd, &fs)) != 0) return false;
            // FUSE/sdcardfs 合成权限，Android/data、obb 下还可能是直挂的 f2fs。
            constexpr unsigned long kSdcardFs = 0x5dca2df5;
            if (fs.f_type == FUSE_SUPER_MAGIC || fs.f_type == kSdcardFs) return true;
            if (opened.st_uid != geteuid()) {
                errno = ESTALE;
                return false;
            }
            return TEMP_FAILURE_RETRY(fchown(fd, uid, gid)) == 0 &&
                   TEMP_FAILURE_RETRY(fchmod(fd, kMode)) == 0;
        }

        bool prepare_dir(const std::string &root, const std::string &relative,
                         uid_t appUid, bool sdcardFs) {
            // 卷和用户根只允许打开。规则内逐级打开，不跟随符号链接。
            DirectoryFd current(TEMP_FAILURE_RETRY(open(root.c_str(), O_PATH | kDirectory)));
            if (!current.ok()) return false;
            if (relative.empty()) return true;
            size_t start = 0;
            for (;;) {
                const auto end = relative.find('/', start);
                const auto name = relative.substr(start, end - start);
                if (name.empty() || name == "." || name == "..") {
                    errno = EINVAL;
                    return false;
                }
                const int parent = current.get();
                DirectoryFd next(TEMP_FAILURE_RETRY(openat(parent, name.c_str(), O_PATH | kDirectory)));
                if (!next.ok()) {
                    if (errno != ENOENT) return false;
                    const bool created = TEMP_FAILURE_RETRY(mkdirat(parent, name.c_str(), kMode)) == 0;
                    if (!created && errno != EEXIST) return false;
                    struct stat entry{};
                    if (created && TEMP_FAILURE_RETRY(fstatat(parent, name.c_str(), &entry,
                                                              AT_SYMLINK_NOFOLLOW)) != 0) return false;
                    // 并发 EEXIST 只复核类型，不能认领或初始化别人的目录。
                    next.reset(TEMP_FAILURE_RETRY(openat(parent, name.c_str(),
                                                        (created ? O_RDONLY : O_PATH) | kDirectory)));
                    if (!next.ok()) return false;
                    if (created) {
                        const auto path = relative.substr(0, end);
                        const bool data = strncasecmp(path.c_str(), "Android/data/", 13) == 0;
                        const bool obb = strncasecmp(path.c_str(), "Android/obb/", 12) == 0;
                        const uid_t uid = data || obb ? appUid : AID_MEDIA_RW;
                        const gid_t gid = sdcardFs ? AID_MEDIA_RW : data ? AID_EXT_DATA_RW :
                                          obb ? AID_EXT_OBB_RW : AID_MEDIA_RW;
                        if (!initialize_directory(next.get(), entry, uid, gid)) {
                            LOGE("Failed to initialize directory %s: %s", path.c_str(), strerror(errno));
                            return false;
                        }
                        struct stat after{};
                        if (TEMP_FAILURE_RETRY(fstatat(parent, name.c_str(), &after,
                                                       AT_SYMLINK_NOFOLLOW)) != 0 ||
                            !same_directory(entry, after)) return false;
                    }
                }
                if (end == std::string::npos) return true;
                current = std::move(next);
                start = end + 1;
            }
        }

        bool storage_paths(const std::string &path, uid_t uid, bool sdcardFs,
                           std::string &actualRoot, std::string &relative) {
            const uid_t user = uid / AID_USER_OFFSET;
            const auto volumeEnd = path.find('/', sizeof("/storage/") - 1);
            if (!path.starts_with("/storage/") ||
                path.find("//") != std::string::npos || path.find("/./") != std::string::npos ||
                path.find("/../") != std::string::npos || path.ends_with('/') ||
                path.ends_with("/.") || path.ends_with("/..")) {
                errno = EINVAL;
                return false;
            }
            auto root = path.substr(0, volumeEnd);
            if (strcasecmp(root.c_str(), "/storage/self") == 0) {
                errno = EINVAL;
                return false;
            }
            // 只有模拟卷带显式用户段。物理卷从卷根开始，不得把第一级目录当成用户。
            if (strcasecmp(root.c_str(), "/storage/emulated") == 0) {
                root += "/" + std::to_string(user);
            }
            if (path != root && !path.starts_with(root + '/')) {
                errno = EINVAL;
                return false;
            }
            actualRoot = sdcardFs || user == 0 ? root :
                    StringPrintf("/mnt/user/%u", user) + root.substr(sizeof("/storage") - 1);
            relative = path == root ? "" : path.substr(root.size() + 1);
            return true;
        }
    }

    /// @see /system/vold/Utils.cpp PrepareAndroidDirs()
    jboolean auto_prepare_dirs(JNIEnv *env, jclass clazz, jobjectArray jdirs, jint juid) {
        if (jdirs == nullptr || juid < 0) return JNI_FALSE;
        const bool sdcardFs = !storage_platform::is_fuse_available();
        for (int i = 0, length = env->GetArrayLength(jdirs); i < length; i++) {
            auto jdir = (jstring) env->GetObjectArrayElement(jdirs, i);
            if (jdir == nullptr) return JNI_FALSE;
            const char *dir = env->GetStringUTFChars(jdir, nullptr);
            if (dir == nullptr) {
                env->DeleteLocalRef(jdir);
                return JNI_FALSE;
            }
            std::string root, relative;
            const bool ok = storage_paths(dir, juid, sdcardFs, root, relative) &&
                            prepare_dir(root, relative, juid, sdcardFs);
            if (!ok) LOGE("Failed to prepare directory %s: %s", dir, strerror(errno));
            env->ReleaseStringUTFChars(jdir, dir);
            env->DeleteLocalRef(jdir);
            if (!ok) return JNI_FALSE;
        }
        return JNI_TRUE;
    }

    namespace {
        bool valid_owner_root(const std::string &path, jint appUid) {
            if (appUid < 0) return false;
            const auto prefix = "/storage/emulated/" + std::to_string(appUid / AID_USER_OFFSET) +
                                "/Android/data/";
            if (!path.starts_with(prefix)) return false;
            const auto package = path.substr(prefix.size());
            return !package.empty() && package.size() <= NAME_MAX && package.front() != '.' &&
                   package.back() != '.' && package.find("..") == std::string::npos &&
                   package.find_first_not_of("abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMNOPQRSTUVWXYZ"
                                             "0123456789_.") == std::string::npos;
        }

        // st_dev 不能区分同卷 bind mount。无法核验时不进入该子树。
        int mount_id(int fd) {
            const auto path = "/proc/self/fdinfo/" + std::to_string(fd);
            FILE *info = fopen(path.c_str(), "re");
            if (!info) return -1;
            char line[128];
            int id = -1;
            while (fgets(line, sizeof(line), info)) {
                if (sscanf(line, "mnt_id: %d", &id) == 1) break;
            }
            fclose(info);
            if (id <= 0) errno = EIO;
            return id;
        }

        // 目录遍历期间父目录可能被改名移出包范围。写入前复核 fd 的完整路径。
        bool still_at(int fd, const std::string &path) {
            const auto link = "/proc/self/fd/" + std::to_string(fd);
            std::string actual(path.size() + 1, ' ');
            const auto size = TEMP_FAILURE_RETRY(readlink(link.c_str(), actual.data(), actual.size()));
            return size == static_cast<ssize_t>(path.size()) && actual.starts_with(path);
        }

        struct OwnerRepair {
            uid_t uid;
            gid_t gid;
            int mount;

            void repair(int parent, const char *name, const std::string &path, int depth) const {
                const auto fail = [&](const char *step, int error) {
                    LOGW("owner repair uid=%u step=%s errno=%d path=%s", uid, step, error, path.c_str());
                };
                if (depth > 128 || path.size() >= PATH_MAX) return fail("limit", ENAMETOOLONG);
                struct stat entry{};
                if (TEMP_FAILURE_RETRY(fstatat(parent, name, &entry, AT_SYMLINK_NOFOLLOW))) {
                    if (depth || errno != ENOENT) fail("lookup", errno);
                    return;
                }
                const bool directory = S_ISDIR(entry.st_mode);
                if (!directory && (!depth || !S_ISREG(entry.st_mode))) return fail("type", EINVAL);
                if (!directory && entry.st_nlink != 1) return fail("links", EMLINK);
                const int flags = O_NOFOLLOW | O_CLOEXEC | (directory ? O_RDONLY | O_DIRECTORY : O_PATH);
                DirectoryFd fd(TEMP_FAILURE_RETRY(openat(parent, name, flags)));
                if (!fd.ok()) return fail("open", errno);
                struct stat opened{};
                if (TEMP_FAILURE_RETRY(fstat(fd.get(), &opened))) return fail("stat", errno);
                if (entry.st_dev != opened.st_dev || entry.st_ino != opened.st_ino ||
                    (directory ? !S_ISDIR(opened.st_mode) : !S_ISREG(opened.st_mode))) {
                    return fail("identity", ESTALE);
                }
                const int id = mount_id(fd.get());
                if (id <= 0 || id != mount) return fail("mount", id <= 0 ? errno : EXDEV);
                if (directory) {
                    DIR *dir = fdopendir(fd.get());
                    if (!dir) return fail("fdopendir", errno);
                    (void)fd.release(); // DIR 接管描述符，仅通过 closedir 释放。
                    for (;;) {
                        errno = 0;
                        const auto child = readdir(dir);
                        if (!child) {
                            if (errno) fail("read", errno);
                            break;
                        }
                        const char *leaf = child->d_name;
                        if (!strcmp(leaf, ".") || !strcmp(leaf, "..")) continue;
                        repair(dirfd(dir), leaf, path + '/' + leaf, depth + 1);
                    }
                    apply(dirfd(dir), path, true, fail);
                    if (closedir(dir)) fail("close", errno);
                } else {
                    apply(fd.get(), path, false, fail);
                }
            }

            void apply(int fd, const std::string &path, bool directory, const auto &fail) const {
                struct stat current{};
                if (TEMP_FAILURE_RETRY(fstat(fd, &current))) return fail("recheck", errno);
                if (!directory && current.st_nlink != 1) return fail("links", EMLINK);
                if (current.st_uid == uid && current.st_gid == gid) return;
                if (!still_at(fd, path)) return fail("location", ESTALE);
                if (TEMP_FAILURE_RETRY(fchownat(fd, "", uid, gid, AT_EMPTY_PATH))) fail("chown", errno);
            }
        };

        void repair_owner(const std::string &path, uid_t uid, gid_t gid) {
            DirectoryFd parent(TEMP_FAILURE_RETRY(open("/", O_PATH | kDirectory)));
            size_t start = 1;
            while (parent.ok()) {
                const auto end = path.find('/', start);
                const auto name = path.substr(start, end - start);
                if (end == std::string::npos) {
                    const int mount = mount_id(parent.get()); // Android/data 自身可为挂载点。
                    if (mount <= 0) break;
                    OwnerRepair{uid, gid, mount}.repair(parent.get(), name.c_str(), path, 0);
                    return;
                }
                parent.reset(TEMP_FAILURE_RETRY(openat(parent.get(), name.c_str(), O_PATH | kDirectory)));
                start = end + 1;
            }
            LOGW("owner repair uid=%u step=root errno=%d path=%s", uid, errno, path.c_str());
        }
    }

    void switch_owner(JNIEnv *env, jclass clazz, jstring jdir, jint juid, jboolean isPrivate) {
        if (jdir == nullptr) return;
        const char *dir = env->GetStringUTFChars(jdir, nullptr);
        if (dir == nullptr) return;
        const std::string path(dir);
        env->ReleaseStringUTFChars(jdir, dir);
        if (!valid_owner_root(path, juid)) {
            LOGW("owner repair uid=%d step=scope errno=%d", juid, EINVAL);
            return;
        }
        repair_owner(path, isPrivate ? juid : AID_MEDIA_RW,
                     isPrivate ? AID_EXT_DATA_RW : AID_EVERYBODY);
    }
}  // namespace FileUtils
