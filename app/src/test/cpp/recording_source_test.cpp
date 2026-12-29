// NDK clang++ --target=aarch64-linux-android29 -std=gnu++20 -ffunction-sections -fdata-sections
// -Iapp/src/main/cpp -Iapp/src/main/cpp/include -static-libstdc++ -Wl,--gc-sections
// app/src/test/cpp/recording_source_test.cpp -llog -o recording_source_test
// 对照组先将 git show efd19894:app/src/main/cpp/Mount.cpp 输出到独立临时目录下的
// mc-recording-source-baseline.cpp，再使用相同命令追加 -I<临时目录> -DLEGACY_PROBE。
// 对照组预期仅隔离子进程触发 SIGABRT。两组均不执行挂载或修改业务路径。
#include <android/fdsan.h>
#include <cassert>
#include <cstdio>
#include <string>
#include <sys/wait.h>

#ifdef LEGACY_PROBE
#include "android-base/stringprintf.cpp"
#include "mc-recording-source-baseline.cpp"
#else
#include "recording_source.h"
#endif

constexpr auto kTarget = "/mnt/user/0/emulated/0/Android/data";

#ifndef LEGACY_PROBE
static void parser_tests() {
    using Result = RecordingSource;
    const std::string volume = "3 1 0:341 / /mnt/user/0/emulated rw master:4 - fuse /dev/fuse rw\n";
    const std::string lower = "4 3 254:46 /media/0/Android/data /mnt/user/0/emulated/0/Android/data rw - f2fs /dev/block/dm-46 rw\n";
    const std::string upper = "6 4 0:341 /0/Android/data /mnt/user/0/emulated/0/Android/data rw - fuse /dev/fuse rw\n";
    const auto parse = [](std::string_view data, size_t chunk = 4096, bool fail = false,
                          const char *target = kTarget, unsigned user = 0) {
        bool interrupted = false;
        return recording_mountinfo::classify(target, user, [&](char *out, size_t size) -> ssize_t {
            if (!interrupted) {
                interrupted = true;
                errno = EINTR;
                return -1;
            }
            if (fail && data.empty()) {
                errno = EIO;
                return -1;
            }
            const auto count = std::min(std::min(size, chunk), data.size());
            if (count) memcpy(out, data.data(), count);
            data.remove_prefix(count);
            return count;
        });
    };
    assert(parse(volume) == Result::ABSENT);
    assert(parse(volume + lower) == Result::ORIGINAL);
    assert(parse("4 3 254:46 /0/Android/data /mnt/user/0/emulated/0/Android/data rw - ext4 /dev/block/dm-46 rw\n") == Result::ORIGINAL);
    for (size_t chunk = 1; chunk <= 128; ++chunk) {
        assert(parse(volume + lower + upper, chunk) == Result::OVERLAY);
        assert(parse(upper + lower + volume, chunk) == Result::OVERLAY);
    }
    assert(parse("3 1 0:123 / /mnt/user/999/emulated rw - fuse /dev/fuse rw\n"
                 "4 3 254:46 /media/999/Android/data /mnt/user/999/emulated/999/Android/data rw - f2fs /dev/block/dm-46 rw\n"
                 "6 4 0:123 /999/Android/data /mnt/user/999/emulated/999/Android/data rw - fuse /dev/fuse rw\n",
                 13, false, "/mnt/user/999/emulated/999/Android/data", 999) == Result::OVERLAY);
    assert(parse(volume + lower + upper, 5, false, kTarget, 999) == Result::UNKNOWN);
    const std::string unrelated = "8 1 0:8 / /mnt/user/0/emulated/0/Android/data/" +
            std::string(9000, 'x') + " rw - tmpfs tmpfs rw\n";
    assert(parse(unrelated + volume + lower + upper) == Result::OVERLAY);
    assert(parse(upper + lower) == Result::UNKNOWN);
    assert(parse(volume + upper) == Result::UNKNOWN);
    assert(parse(volume + lower + upper + lower) == Result::UNKNOWN);
    assert(parse(volume + lower + upper + volume) == Result::UNKNOWN);
    assert(parse(volume + lower + "6 3" + upper.substr(3)) == Result::UNKNOWN);
    assert(parse(volume + lower + "6 4 0:999" + upper.substr(9)) == Result::UNKNOWN);
    assert(parse(volume + lower + upper, 3, true) == Result::UNKNOWN);
    assert(parse(volume + lower + upper.substr(0, upper.size() - 1)) == Result::UNKNOWN);
    assert(parse(volume + lower + "broken\n") == Result::UNKNOWN);
    assert(parse("") == Result::UNKNOWN);
    assert(parse(volume + "99999999999999999999" + lower.substr(1)) == Result::UNKNOWN);
}
#endif

int main() {
#ifndef LEGACY_PROBE
    parser_tests();
#endif
    const auto before = recording_source(kTarget, 0);
    const auto pid = sys_fork();
    assert(pid >= 0);
    if (!pid) {
        android_fdsan_set_error_level(ANDROID_FDSAN_ERROR_LEVEL_FATAL);
        const int fd = sys_open("/dev/null", O_RDONLY | O_CLOEXEC, 0);
        if (fd < 0) sys__exit(2);
        const auto tag = android_fdsan_create_owner_tag(ANDROID_FDSAN_OWNER_TYPE_DIR, 123);
        android_fdsan_exchange_owner_tag(fd, 0, tag);
        if (sys_close(fd) != 0 || android_fdsan_get_owner_tag(fd) != tag) sys__exit(3);
        for (int i = 0; i < 256; ++i) {
            if (recording_source(kTarget, 0) != before) sys__exit(4);
            if (android_fdsan_get_owner_tag(fd) != tag) sys__exit(5);
            if (sys_open("/dev/null", O_RDONLY | O_CLOEXEC, 0) != fd || sys_close(fd) != 0) sys__exit(6);
        }
        sys__exit(0);
    }
    int status;
    assert(TEMP_FAILURE_RETRY(waitpid(pid, &status, 0)) == pid);
#ifdef LEGACY_PROBE
    assert(WIFSIGNALED(status) && WTERMSIG(status) == SIGABRT);
    puts("PASS legacy recording_source: tagged child SIGABRT");
#else
    assert(WIFEXITED(status) && WEXITSTATUS(status) == 0);
    puts("PASS recording_source: parser and 256 tagged reads");
#endif
}
