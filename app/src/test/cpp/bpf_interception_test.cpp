// clang++ -std=c++20 -Iapp/src/main/cpp -fsyntax-only app/src/test/cpp/bpf_interception_test.cpp
#include "inline/bpf_interception.h"

namespace {
    struct Request {
        struct { unsigned uid; } ctx;
    };

    constexpr bool matchesLegacyPolicy() {
        constexpr Request root{{0}}, app{{10234}};
        const Request *requests[] = {nullptr, &root, &app};
        constexpr int descriptors[] = {-2, -1, 0, 1, 2147483647};
        constexpr bool flags[] = {false, true};
        for (int fd : descriptors) {
            for (bool blockAll : flags) {
                for (bool recording : flags) {
                    for (auto request : requests) {
                        const bool old = fd < 0 ? false : (blockAll || fd >= 0) &&
                                (recording || (request && request->ctx.uid == 0));
                        if (bpf_hook::interceptBacking(fd, recording, request) != old) return false;
                    }
                }
            }
        }
        return true;
    }
    static_assert(matchesLegacyPolicy());
}
