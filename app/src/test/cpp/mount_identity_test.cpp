// 独立 NDK 测试。clang++ --target=aarch64-linux-android26 -std=gnu++20
// -Iapp/src/main/cpp/include -static-libstdc++ app/src/test/cpp/mount_identity_test.cpp -o identity_test
#include <cassert>
#include <cstdio>
#include <initializer_list>
#include "mount_identity.h"

#define STAT_PREFIX "123 (process ) (with spaces)) S  4 5 6 7 8 9 10 11 12 13 14 15 16 17 18 19 20 21 "

int main() {
    unsigned long long ticks = 0;
    assert(mount_identity::parse_start(STAT_PREFIX "12345 23 24\n", &ticks) && ticks == 12345);
    assert(mount_identity::parse_start(STAT_PREFIX "18446744073709551615 23", &ticks));
    assert(ticks == ULLONG_MAX);
    for (auto stat : {"", "123 (x) S 0", STAT_PREFIX, STAT_PREFIX "12", STAT_PREFIX "0 23", STAT_PREFIX "+2 23",
                      STAT_PREFIX "-1 23", STAT_PREFIX "22a 23", STAT_PREFIX "18446744073709551616 "}) {
        assert(!mount_identity::parse_start(stat, &ticks) && errno == EINVAL && ticks == ULLONG_MAX);
    }
    uid_t uid = 0;
    assert(mount_identity::parse_uid("Name:\tx\nUid:\t0\t1\t1\t1\n", &uid) && uid == 0);
    assert(mount_identity::parse_uid("\nUid:\t99912345 1\n", &uid) && uid == 99912345);
    assert(mount_identity::parse_uid("\nUid:\t2147483647\t", &uid) && uid == INT_MAX);
    for (auto status : {"", "Name:\tUid:\t10 1", "\nUid:\t1", "\nUid:\t-1 ", "\nUid:\t1x ",
                        "\nUid:\t2147483648 ", "\nUid:\t18446744073709551617 "}) {
        assert(!mount_identity::parse_uid(status, &uid) && errno == EINVAL && uid == INT_MAX);
    }
    assert(!read_process_start_time(0, &ticks) && errno == EINVAL);
    assert(!read_process_uid(-1, &uid) && errno == EINVAL);
    assert(!read_process_uid(getpid(), nullptr) && errno == EINVAL);
    assert(!read_process_start_time(getpid(), nullptr) && errno == EINVAL);
    assert(!read_process_start_time(INT_MAX, &ticks) && errno == ENOENT);
    const int slot = sys_open("/dev/null", O_RDONLY, 0);
    assert(slot >= 0 && sys_close(slot) == 0);
    assert(read_process_start_time(getpid(), &ticks) && ticks > 0);
    for (int i = 0; i < 256; ++i) {
        unsigned long long after = 0;
        assert(read_process_uid(getpid(), &uid) && uid == getuid());
        assert(read_process_start_time(getpid(), &after) && after == ticks);
    }
    assert(sys_open("/dev/null", O_RDONLY, 0) == slot && sys_close(slot) == 0);
    puts("mount_identity_test passed");
}
