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
#include "obfs-string.h"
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

    void chownRecursively(const char *path, uid_t uid, gid_t gid) {
        DIR *pDir = opendir(path);
        if (pDir != nullptr) {
            struct dirent *file;
            while ((file = readdir(pDir)) != nullptr) {
                if (!strcmp(file->d_name, "."_iobfs.c_str()) ||
                    !strcmp(file->d_name, ".."_iobfs.c_str())) {
                    continue;
                }
                char child[PATH_MAX];
                snprintf(child, sizeof(child), "%s/%s"_iobfs.c_str(), path, file->d_name);

                chownRecursively(child, uid, gid);
            }
            closedir(pDir);
        }
        TEMP_FAILURE_RETRY(chown(path, uid, gid));
    }

    // Mirrors vold's app-dir owner repair for redirected Android/data and Android/obb paths.
    void switch_owner(JNIEnv *env, jclass clazz, jstring jdir, jint juid, jboolean isPrivate) {
        const char *dir = env->GetStringUTFChars(jdir, nullptr);
        const uid_t uid = isPrivate ? juid : AID_MEDIA_RW;
        const gid_t gid = isPrivate ? AID_EXT_DATA_RW : AID_EVERYBODY;
        chownRecursively(dir, uid, gid);
        env->ReleaseStringUTFChars(jdir, dir);
    }
}  // namespace FileUtils
