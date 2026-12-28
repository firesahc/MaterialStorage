#pragma once

#include <cerrno>
#include <charconv>
#include <fcntl.h>
#include <string_view>
#include "linux_syscall_support.h"

enum class RecordingSource { ORIGINAL, OVERLAY, ABSENT, UNKNOWN };

namespace recording_mountinfo {
using View = std::string_view;

// sys_fork 后不能让 stdio 接管可能带有父进程残留所有权标签的 fd。
// 按字段消耗输入，不保存整行。超长路径、选项等不会与短目标发生前缀匹配。
template<class Read>
class Fields {
    Read &read;
    char block[4096];
    size_t at = 0, size = 0;
    char token[128];

public:
    explicit Fields(Read &read) : read(read) {}

    // 返回字段结束符。仅在行边界允许 EOF，残缺字段、空字段或读错均为 -1。
    int next(View &value) {
        size_t used = 0;
        bool overflow = false;
        for (;;) {
            if (at == size) {
                const auto n = TEMP_FAILURE_RETRY(read(block, sizeof(block)));
                if (n <= 0) return n == 0 && used == 0 ? 0 : -1;
                size = n;
                at = 0;
            }
            const auto c = block[at++];
            if (c == '\0') return -1;
            if (c == ' ' || c == '\n') {
                if (!used) return -1;
                value = overflow ? View{} : View(token, used);
                return c;
            }
            if (used < sizeof(token)) token[used++] = c;
            else overflow = true;
        }
    }
};

inline bool number(View token, unsigned &value) {
    if (token.empty()) return false;
    const auto end = token.data() + token.size();
    const auto parsed = std::from_chars(token.data(), end, value);
    return parsed.ec == std::errc{} && parsed.ptr == end;
}

struct Device {
    unsigned majorId = 0, minorId = 0;
    bool operator==(const Device &) const = default;

    bool parse(View token) {
        const auto split = token.find(':');
        return split != View::npos && number(token.substr(0, split), majorId) &&
               number(token.substr(split + 1), minorId);
    }
};

template<class Read>
RecordingSource classify(View target, unsigned user, Read read) {
    constexpr auto unknown = RecordingSource::UNKNOWN;
    char digits[10];
    const auto end = std::to_chars(digits, digits + sizeof(digits), user).ptr;
    const View userId(digits, end - digits);
    constexpr View prefix = "/mnt/user/", middle = "/emulated", suffix = "/Android/data";
    const auto volumeLength = prefix.size() + userId.size() + middle.size();
    if (target.size() != volumeLength + 1 + userId.size() + suffix.size() ||
        !target.starts_with(prefix) || target.substr(prefix.size(), userId.size()) != userId ||
        !target.substr(prefix.size() + userId.size()).starts_with(middle) ||
        target[volumeLength] != '/' || target.substr(volumeLength + 1, userId.size()) != userId ||
        !target.ends_with(suffix)) return unknown;
    const auto volume = target.substr(0, volumeLength), root = target.substr(volumeLength);
    Fields<Read> input(read);
    bool any = false, hasVolume = false;
    unsigned lower = 0, upperParent = 0;
    Device fuseDevice, overlayDevice;
    for (;;) {
        View token;
        const int first = input.next(token);
        if (first == 0) break;
        unsigned id, parent;
        Device device;
        if (first != ' ' || !number(token, id) || !id ||
            input.next(token) != ' ' || !number(token, parent) ||
            input.next(token) != ' ' || !device.parse(token) || input.next(token) != ' ') return unknown;
        const bool directRoot = token == root;
        const bool mediaRoot = token.starts_with("/media/") && token.substr(6) == root;
        if (input.next(token) != ' ') return unknown;
        const bool isVolume = token == volume, isTarget = token == target;
        // 跳过挂载选项和可选字段，直到独立的 '-' 分隔符。
        if (input.next(token) != ' ') return unknown;
        do {
            if (input.next(token) != ' ') return unknown;
        } while (token != "-");
        if (input.next(token) != ' ') return unknown;
        const bool direct = token == "f2fs" || token == "ext4", fuse = token == "fuse";
        if (input.next(token) != ' ') return unknown;
        const bool isFuse = fuse && token == "/dev/fuse";
        int last;
        do { last = input.next(token); } while (last == ' ');
        if (last != '\n') return unknown;
        any = true;
        if (isVolume && isFuse) {
            if (hasVolume) return unknown;
            hasVolume = true;
            fuseDevice = device;
        }
        if (!isTarget) continue;
        if (direct && (directRoot || mediaRoot) && !lower) {
            lower = id;
        } else if (isFuse && directRoot && !upperParent && parent) {
            upperParent = parent;
            overlayDevice = device;
        } else {
            return unknown;
        }
    }
    if (!any) return unknown;
    if (!upperParent) return lower ? RecordingSource::ORIGINAL : RecordingSource::ABSENT;
    return lower == upperParent && hasVolume && overlayDevice == fuseDevice
            ? RecordingSource::OVERLAY : unknown;
}
}  // namespace recording_mountinfo

static RecordingSource recording_source(const char *target, unsigned user) {
    const int fd = TEMP_FAILURE_RETRY(sys_open("/proc/self/mountinfo", O_RDONLY | O_CLOEXEC, 0));
    if (fd < 0) return RecordingSource::UNKNOWN;
    const auto result = recording_mountinfo::classify(target, user, [fd](char *buffer, size_t size) {
        return sys_read(fd, buffer, size);
    });
    return sys_close(fd) == 0 ? result : RecordingSource::UNKNOWN;
}
