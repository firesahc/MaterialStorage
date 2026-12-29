// Linux: c++ -std=c++20 app/src/test/cpp/migration_test.cpp -o migration_test
// NDK: clang++ --target=aarch64-linux-android26 -std=c++20 -static-libstdc++
//      app/src/test/cpp/migration_test.cpp -o migration_test
// 在 shell 权限下运行，仅操作 mkdtemp 创建的独占目录。
#include <cerrno>
#include <cstdio>
#include <cstdlib>
#include <filesystem>
#include <fstream>
#include <string>
#include <fcntl.h>
#include <sys/stat.h>
#include <sys/syscall.h>
#include <unistd.h>

namespace fixture {
namespace fs = std::filesystem;
static std::string root;

static void check(bool ok, const char *condition, int line) {
    if (ok) return;
    std::fprintf(stderr, "migration_test:%d failed: %s (errno=%d)\n", line, condition, errno);
    std::exit(1);
}
#define CHECK(x) fixture::check((x), #x, __LINE__)

static std::string path(const std::string &name) { return root + '/' + name; }

static void put(const std::string &name, const std::string &contents) {
    std::ofstream file(path(name), std::ios::binary);
    file << contents;
    file.close();
    CHECK(file.good());
}

static std::string get(const std::string &name) {
    std::ifstream file(path(name), std::ios::binary);
    CHECK(file.good());
    return {std::istreambuf_iterator<char>(file), {}};
}

enum class Fault {
    None, Denied, TargetRace, CrossVolume, Full, Cancel, IoError, Interrupted, Short, Insert,
    Replace, ReplaceOutput, BeforeRename, AfterRename, CtimeOnly, RestoreMtime
};
static Fault fault;
static int writes;

static int renameFile(int fromDir, const char *from, int toDir, const char *to, unsigned flags) {
    CHECK(flags == 1u); // RENAME_NOREPLACE，不能退化为覆盖式 rename。
    if (fault == Fault::TargetRace) {
        int fd = openat(toDir, to, O_CREAT | O_EXCL | O_WRONLY, 0600);
        CHECK(fd >= 0 && write(fd, "race", 4) == 4 && close(fd) == 0);
    } else if (fault == Fault::BeforeRename) {
        CHECK(rename(path("before").c_str(), path("before-saved").c_str()) == 0);
        put("before", "replacement");
    } else if (fault != Fault::None && fault != Fault::AfterRename) {
        errno = fault == Fault::Denied ? EACCES : EXDEV;
        return -1;
    }
    int result = static_cast<int>(syscall(SYS_renameat2, fromDir, from, toDir, to, flags));
    if (result == 0 && fault == Fault::AfterRename) {
        CHECK(rename(path("after-out").c_str(), path("after-saved").c_str()) == 0);
        put("after-out", "replacement");
    }
    return result;
}

static constexpr off_t versionSize = 2 * 65536 + 1;
static bool versionChanged;

static void changeVersion() {
    int fd = open(path("version").c_str(), O_RDWR);
    struct stat before{}, after{};
    CHECK(fd >= 0 && fstat(fd, &before) == 0);
    // 改动最后一块的末字节，确保只比较第一块不能通过测试。
    if (fault == Fault::RestoreMtime) CHECK(pwrite(fd, "b", 1, versionSize - 1) == 1);
    const timespec times[] = {before.st_atim, before.st_mtim};
    // 同一时钟节拍内连续写入时，ctime 可能尚未变化。
    for (int attempt = 0; attempt < 100; ++attempt) {
        CHECK(futimens(fd, times) == 0 && fstat(fd, &after) == 0);
        if (before.st_ctim.tv_sec != after.st_ctim.tv_sec ||
            before.st_ctim.tv_nsec != after.st_ctim.tv_nsec) break;
        usleep(1000);
    }
    CHECK(close(fd) == 0);
    CHECK(before.st_ctim.tv_sec != after.st_ctim.tv_sec ||
          before.st_ctim.tv_nsec != after.st_ctim.tv_nsec);
    CHECK(before.st_mtim.tv_sec == after.st_mtim.tv_sec &&
          before.st_mtim.tv_nsec == after.st_mtim.tv_nsec);
    CHECK(before.st_size == after.st_size);
    versionChanged = true;
}

static ssize_t writeFile(int fd, const void *data, size_t size) {
    ++writes;
    if (fault == Fault::Interrupted && writes == 1) {
        errno = EINTR;
        return -1;
    }
    const bool fail = fault == Fault::Full || fault == Fault::Cancel || fault == Fault::IoError;
    if (fail && writes > 1) {
        errno = fault == Fault::Full ? ENOSPC : fault == Fault::Cancel ? ECANCELED : EIO;
        return -1;
    }
    if (writes == 1 && (fault == Fault::Short || fail)) size = 1;
    ssize_t n = write(fd, data, size);
    if ((fault == Fault::CtimeOnly || fault == Fault::RestoreMtime) &&
        lseek(fd, 0, SEEK_CUR) == versionSize) changeVersion();
    if (writes == 1 && fault == Fault::Insert) put("tree/added", "late");
    if (writes == 1 && fault == Fault::Replace) {
        CHECK(rename(path("source").c_str(), path("original").c_str()) == 0);
        put("source", "replacement");
    }
    if (writes == 1 && fault == Fault::ReplaceOutput) {
        CHECK(rename(path("another/file").c_str(), path("saved").c_str()) == 0);
        put("another/file", "fake"); // 与原内容等长，仅比较长度不能辨认替换。
    }
    return n;
}
} // namespace fixture

#define MIGRATION_HOST_TEST 1
#define MIGRATION_RENAME fixture::renameFile
#define MIGRATION_WRITE fixture::writeFile
#include "../../main/cpp/Migration.cpp"
#undef MIGRATION_WRITE
#undef MIGRATION_RENAME

namespace fixture {
static int migrate(const std::string &from, const std::string &to, Fault mode = Fault::None,
                   const std::string &alternate = "", bool copy = false) {
    writes = 0;
    versionChanged = false;
    fault = mode;
    return migration::run(path(from), alternate.empty() ? "" : path(alternate), path(to), copy);
}

static bool rejected(int code) { return code == 0 || code == 6; }

static void conflicts() {
    put("source", "first");
    put("other", "second");
    CHECK(rejected(migrate("source", "source")));
    CHECK(rejected(migrate("source", "other")));
    CHECK(rejected(migrate("source", "other", Fault::None, "", true)));
    CHECK(rejected(migrate("source", "unused", Fault::None, "other")));
    CHECK(rejected(migrate("missing", "unused")));
    CHECK(rejected(migrate("source", "unused", Fault::Denied)) && writes == 0);
    CHECK(!fs::exists(path("unused")));
    CHECK(rejected(migrate("source", "raced", Fault::TargetRace)));
    CHECK(get("raced") == "race" && get("source") == "first" && get("other") == "second");
    CHECK(symlink("source", path("symlink").c_str()) == 0);
    CHECK(rejected(migrate("symlink", "unused")) && !fs::exists(path("unused")));
    CHECK(fs::is_symlink(path("symlink")) && get("source") == "first");
    CHECK(fs::create_directory(path("tree")));
    put("tree/file", "leaf");
    CHECK(symlink("tree", path("link-dir").c_str()) == 0);
    CHECK(rejected(migrate("source", "link-dir/alias")) && !fs::exists(path("tree/alias")));
    CHECK(rejected(migrate("source", "tree/../alias")) && !fs::exists(path("alias")));
    CHECK(rejected(migrate("tree", "tree/new/child")));
    CHECK(!fs::exists(path("tree/new")));
    CHECK(rejected(migrate("tree/file", "tree")) && get("tree/file") == "leaf");
}

static void operations() {
    put("linked", "same file");
    // Android shell 的 SELinux 策略可能禁止创建硬链接，此时仍验证同一路径去重。
    const bool linked = link(path("linked").c_str(), path("duplicate").c_str()) == 0;
    if (!linked) {
        CHECK(errno == EACCES || errno == EPERM || errno == EOPNOTSUPP);
        std::puts("hard link unavailable, testing repeated source path");
    }
    CHECK(migrate("linked", "moved-once", Fault::None, linked ? "duplicate" : "linked") == 1);
    CHECK(!fs::exists(path("linked")) && get("moved-once") == "same file");
    if (linked) CHECK(fs::equivalent(path("moved-once"), path("duplicate")));
    CHECK(migrate("source", "new/file") == 1);
    CHECK(!fs::exists(path("source")) && get("new/file") == "first");
    CHECK(rejected(migrate("source", "new/file")) && get("new/file") == "first");
    CHECK(migrate("missing", "selected", Fault::None, "other") == 2);
    CHECK(!fs::exists(path("other")) && get("selected") == "second");
    CHECK(migrate("selected", "copied", Fault::None, "", true) == 3);
    CHECK(get("copied") == "second" && get("selected") == "second");
    CHECK(migrate("tree", "moved") == 1);
    CHECK(!fs::exists(path("tree")) && get("moved/file") == "leaf");
    CHECK(migrate("moved", "tree", Fault::CrossVolume) == 4);
    CHECK(get("moved/file") == "leaf" && get("tree/file") == "leaf");
}

static void identityChanges() {
    std::string content(versionSize, 'a');
    put("version", content);
    CHECK(migrate("version", "ctime-only", Fault::CtimeOnly) == 4 && versionChanged);
    CHECK(get("version") == content && get("ctime-only") == content);
    CHECK(migrate("version", "same-mtime", Fault::RestoreMtime) == 5 && versionChanged);
    CHECK(get("same-mtime") == content);
    content.back() = 'b';
    CHECK(get("version") == content);
    put("before", "expected");
    CHECK(migrate("before", "before-out", Fault::BeforeRename) == 7);
    CHECK(get("before-saved") == "expected" && get("before-out") == "replacement");
    put("after", "expected");
    CHECK(migrate("after", "after-out", Fault::AfterRename) == 7);
    CHECK(get("after-saved") == "expected" && get("after-out") == "replacement");
    CHECK(migrate("tree", "another", Fault::ReplaceOutput) == 5);
    CHECK(get("another/file") == "fake" && get("tree/file") == "leaf" && get("saved") == "leaf");
}

static void fallback() {
    const std::string content(256 * 1024 + 1, 'a');
    put("source", content);
    CHECK(migrate("source", "full", Fault::Full) == 5 && writes > 1);
    CHECK(get("source") == content && get("full") == "a");
    CHECK(migrate("source", "cancel", Fault::Cancel) == 5 && writes > 1);
    CHECK(get("source") == content && get("cancel") == "a");
    CHECK(migrate("source", "io-error", Fault::IoError) == 5 && writes > 1);
    CHECK(get("source") == content && get("io-error") == "a");
    CHECK(migrate("source", "short", Fault::Short) == 4 && writes > 1);
    CHECK(get("source") == content && get("short") == content);
    CHECK(migrate("source", "interrupted", Fault::Interrupted) == 4 && writes > 1);
    CHECK(get("source") == content && get("interrupted") == content);
    const int added = migrate("tree", "insert", Fault::Insert);
    CHECK((added == 4 || added == 5) && get("tree/file") == "leaf" && get("tree/added") == "late");
    const int replaced = migrate("source", "replaced", Fault::Replace);
    CHECK((replaced == 4 || replaced == 5) && get("source") == "replacement");
    CHECK(get("original") == content);
}
} // namespace fixture

int main() {
#ifdef __ANDROID__
    char pattern[] = "/data/local/tmp/mc-migration-XXXXXX";
#else
    char pattern[] = "/tmp/mc-migration-XXXXXX";
#endif
    CHECK(mkdtemp(pattern) != nullptr);
    fixture::root = pattern;
    std::atexit([] {
        std::error_code ec;
        std::filesystem::remove_all(fixture::root, ec);
        if (ec) {
            std::fprintf(stderr, "cleanup failed: %s\n", fixture::root.c_str());
            std::_Exit(1);
        }
    });
    fixture::conflicts();
    fixture::operations();
    fixture::identityChanges();
    fixture::fallback();
    std::puts("migration_test passed");
}
