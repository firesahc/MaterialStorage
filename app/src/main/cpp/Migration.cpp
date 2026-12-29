#include <algorithm>
#include <limits.h>
#include <linux/magic.h>
#include <sys/statfs.h>
#include <cerrno>
#include <dirent.h>
#include <fcntl.h>
#include <memory>
#include <string>
#include <sys/stat.h>
#include <sys/syscall.h>
#include <unistd.h>

#ifndef MIGRATION_RENAME
#define MIGRATION_RENAME(...) syscall(SYS_renameat2, __VA_ARGS__)
#endif
#ifndef MIGRATION_WRITE
#define MIGRATION_WRITE write
#endif

namespace migration {
namespace {
// Keep in sync with MigrationResult in core/common. Zero is never success.
enum Result { Failed, Moved, MovedAlternate, Copied, Retained, Partial, Conflict, Unknown };
struct Fd {
    int fd;
    explicit Fd(int value = -1) : fd(value) {}
    Fd(const Fd &) = delete;
    Fd &operator=(const Fd &) = delete;
    ~Fd() { if (fd >= 0) close(fd); }
    void reset(int value) {
        if (fd >= 0) close(fd);
        fd = value;
    }
};

bool same(const struct stat &a, const struct stat &b) {
    return a.st_dev == b.st_dev && a.st_ino == b.st_ino;
}

bool sameVersion(const struct stat &a, const struct stat &b) {
    return same(a, b) && a.st_size == b.st_size && a.st_mtim.tv_sec == b.st_mtim.tv_sec &&
           a.st_mtim.tv_nsec == b.st_mtim.tv_nsec;
}

bool unchanged(const struct stat &a, const struct stat &b) {
    return sameVersion(a, b) && a.st_ctim.tv_sec == b.st_ctim.tv_sec &&
           a.st_ctim.tv_nsec == b.st_ctim.tv_nsec;
}

// FUSE can update only ctime while copying. In that case verify every byte, with both
// descriptors still pinned. The source is retained even after successful verification.
bool equalBytes(int input, int output, off_t size) {
    auto left = std::make_unique<char[]>(65536);
    auto right = std::make_unique<char[]>(65536);
    for (off_t pos = 0; pos < size;) {
        const auto n = std::min<off_t>(size - pos, 65536);
        if (pread(input, left.get(), n, pos) != n || pread(output, right.get(), n, pos) != n ||
            !std::equal(left.get(), left.get() + n, right.get())) return false;
        pos += n;
    }
    return true;
}

bool valid(const std::string &path) {
    return path.size() > 1 && path.size() < PATH_MAX && path.front() == '/' &&
           path.back() != '/' && path.find('\0') == std::string::npos &&
           path.find("//") == std::string::npos && path.find("/./") == std::string::npos &&
           path.find("/../") == std::string::npos && !path.ends_with("/.") && !path.ends_with("/..");
}

// Resolve each parent once, without following links. Never create inside the source tree,
// including when a bind mount gives the source directory a second name.
struct Entry {
    Fd parent;
    std::string leaf;
    struct stat info{};
    bool exists = false;

    bool resolve(const std::string &path, const struct stat *source = nullptr) {
        constexpr int flags = O_DIRECTORY | O_CLOEXEC | O_NOFOLLOW | O_PATH;
        parent.reset(open("/", flags));
        if (parent.fd < 0) return false;
        size_t start = 1;
        for (;;) {
            const auto slash = path.find('/', start);
            if (slash == std::string::npos) break;
            const auto name = path.substr(start, slash - start);
            int child = openat(parent.fd, name.c_str(), flags);
            if (child < 0 && errno == ENOENT) {
                if (!source) return true;
                if (mkdirat(parent.fd, name.c_str(), 0770) && errno != EEXIST) return false;
                child = openat(parent.fd, name.c_str(), flags);
            }
            if (child < 0) return false;
            parent.reset(child);
            struct stat dir{};
            if (source && (fstat(child, &dir) || same(dir, *source))) return false;
            start = slash + 1;
        }
        leaf = path.substr(start);
        if (fstatat(parent.fd, leaf.c_str(), &info, AT_SYMLINK_NOFOLLOW)) return errno == ENOENT;
        exists = true;
        return S_ISREG(info.st_mode) || S_ISDIR(info.st_mode);
    }
};

bool copyFile(int input, int output, off_t size) {
    auto buffer = std::make_unique<char[]>(65536);
    while (size > 0) {
        const ssize_t count = read(input, buffer.get(), std::min<off_t>(size, 65536));
        if (count < 0 && errno == EINTR) continue;
        if (count <= 0) return false;
        for (ssize_t offset = 0; offset < count;) {
            const ssize_t n = MIGRATION_WRITE(output, buffer.get() + offset, count - offset);
            if (n < 0 && errno == EINTR) continue;
            if (n <= 0) return false;
            offset += n;
        }
        size -= count;
    }
    return fsync(output) == 0;
}

// Only exclusive creates. Even when a copy fails, never recursively remove either tree.
bool copyEntry(int source, const char *name, const struct stat &before, int target,
               const char *dest, bool &created, struct stat &root, int depth = 0) {
    if (depth > 128 || (depth && same(root, before))) return false;
    const bool directory = S_ISDIR(before.st_mode);
    if (!directory && !S_ISREG(before.st_mode)) return false;
    constexpr int flags = O_CLOEXEC | O_NOFOLLOW;
    Fd input(openat(source, name, O_RDONLY | O_NONBLOCK | flags | (directory ? O_DIRECTORY : 0)));
    struct stat current{};
    if (input.fd < 0 || fstat(input.fd, &current) || !unchanged(before, current)) return false;
    // Keep the created inode pinned until the name has been checked, even on FUSE.
    Fd output;
    struct stat written{};
    if (!directory) {
        output.reset(openat(target, dest, O_RDWR | O_CREAT | O_EXCL | flags, 0600));
        if (output.fd < 0) return false;
        created = true;
        if (fstat(output.fd, &written) || !copyFile(input.fd, output.fd, before.st_size)) return false;
    } else {
        if (mkdirat(target, dest, 0700)) return false;
        created = true;
        output.reset(openat(target, dest, O_RDONLY | O_DIRECTORY | flags));
        if (output.fd < 0 || fstat(output.fd, &written)) return false;
        if (!depth) root = written;
        std::unique_ptr<DIR, int(*)(DIR*)> dir(fdopendir(input.fd), closedir);
        if (!dir) return false;
        input.fd = -1; // DIR owns the descriptor.
        for (;;) {
            errno = 0;
            const auto item = readdir(dir.get());
            if (!item) {
                if (errno) return false;
                break;
            }
            const std::string child(item->d_name);
            if (child == "." || child == "..") continue;
            struct stat entry{};
            if (fstatat(dirfd(dir.get()), child.c_str(), &entry, AT_SYMLINK_NOFOLLOW) ||
                entry.st_dev != before.st_dev ||
                !copyEntry(dirfd(dir.get()), child.c_str(), entry, output.fd, child.c_str(),
                           created, root, depth + 1)) return false;
        }
    }
    if (fstatat(source, name, &current, AT_SYMLINK_NOFOLLOW)) return false;
    if (!unchanged(before, current)) {
        if (directory || !sameVersion(before, current) ||
            !equalBytes(input.fd, output.fd, before.st_size)) return false;
        struct stat checked{};
        if (fstatat(source, name, &checked, AT_SYMLINK_NOFOLLOW) || !unchanged(current, checked))
            return false;
    }
    return !fstatat(target, dest, &current, AT_SYMLINK_NOFOLLOW) && same(written, current) &&
           (directory || before.st_size == current.st_size);
}
} // namespace

int run(const std::string &from, const std::string &alternate, const std::string &target, bool copy) {
    if (!valid(from) || !valid(target) || (!alternate.empty() && !valid(alternate))) return Failed;
    Entry primary, other, dest;
    if (!primary.resolve(from) || (!alternate.empty() && !other.resolve(alternate))) return Failed;
    if (primary.exists && other.exists && !same(primary.info, other.info)) return Conflict;
    const auto &src = primary.exists ? primary : other;
    if (!src.exists) return Failed;
    if (!dest.resolve(target, &src.info)) return Failed;
    if (dest.exists) return Conflict;
    struct stat current{};
    if (fstatat(src.parent.fd, src.leaf.c_str(), &current, AT_SYMLINK_NOFOLLOW) ||
        !unchanged(src.info, current)) return Failed;
    if (!copy) {
        constexpr unsigned noReplace = 1; // RENAME_NOREPLACE, also on API 26.
        if (!MIGRATION_RENAME(src.parent.fd, src.leaf.c_str(), dest.parent.fd,
                              dest.leaf.c_str(), noReplace)) {
            if (fstatat(dest.parent.fd, dest.leaf.c_str(), &current, AT_SYMLINK_NOFOLLOW) ||
                !same(src.info, current)) return Unknown;
            return primary.exists ? Moved : MovedAlternate;
        }
        if (errno == EEXIST) return Conflict;
        const int error = errno;
        if (error != EXDEV) {
            // Android FUSE may reject RENAME_NOREPLACE. Never retry with overwrite semantics.
            struct statfs fs{};
            if ((error != EINVAL && error != EOPNOTSUPP) ||
                fstatfs(dest.parent.fd, &fs) || fs.f_type != FUSE_SUPER_MAGIC) return Failed;
        }
    }
    bool created = false;
    struct stat root{};
    if (!copyEntry(src.parent.fd, src.leaf.c_str(), src.info, dest.parent.fd,
                   dest.leaf.c_str(), created, root)) return created ? Partial : Failed;
    return copy ? Copied : Retained;
}
} // namespace migration

#ifndef MIGRATION_HOST_TEST
#include <jni.h>
#include "Migration.h"

// Standard UTF-8 bytes avoid JNI modified UTF-8 changing supplementary characters.
static std::string pathBytes(JNIEnv *env, jbyteArray value) {
    if (!value || env->ExceptionCheck()) return {};
    std::string path(env->GetArrayLength(value), '\0');
    env->GetByteArrayRegion(value, 0, path.size(), reinterpret_cast<jbyte *>(path.data()));
    return path;
}

jint migrate(JNIEnv *env, jobject, jbyteArray from, jbyteArray alternate, jbyteArray target, jboolean copy) {
    const auto first = pathBytes(env, from);
    const auto second = pathBytes(env, alternate);
    const auto dest = pathBytes(env, target);
    if (env->ExceptionCheck() || (alternate && second.empty())) return 0;
    return migration::run(first, second, dest, copy);
}
#endif
