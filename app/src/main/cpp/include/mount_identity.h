#pragma once

#include <cerrno>
#include <climits>
#include <cstring>
#include <fcntl.h>
#include <unistd.h>
#include "linux_syscall_support.h"

// 父进程和 setns 后的子进程复用同一采样逻辑。只使用栈空间和配对的原始 FD 操作。
namespace mount_identity {
    static bool invalid() {
        errno = EINVAL;
        return false;
    }

    template<size_t N>
    static bool read_proc(pid_t pid, const char (&leaf)[N], char (&buffer)[4096]) {
        // 倒序填充十进制 PID，无需格式化字符串或临时分配。
        char storage[sizeof("/proc/") - 1 + 10 + 1 + N];
        char *path = storage + sizeof(storage) - N;
        memcpy(path, leaf, N);
        *--path = '/';
        do {
            *--path = static_cast<char>('0' + pid % 10);
            pid /= 10;
        } while (pid);
        path -= sizeof("/proc/") - 1;
        memcpy(path, "/proc/", sizeof("/proc/") - 1);
        const int fd = TEMP_FAILURE_RETRY(sys_open(path, O_RDONLY | O_CLOEXEC, 0));
        if (fd < 0) return false;
        const ssize_t length = TEMP_FAILURE_RETRY(sys_read(fd, buffer, sizeof(buffer) - 1));
        const int saved_errno = errno;
        sys_close(fd);
        if (length <= 0) {
            errno = length < 0 ? saved_errno : EIO;
            return false;
        }
        buffer[length] = '\0';
        return true;
    }

    // 只接受内核输出的十进制数字，不使用依赖 locale 的格式化转换。
    template<unsigned long long limit>
    static bool decimal(const char *&cursor, unsigned long long &value) {
        if (*cursor < '0' || *cursor > '9') return false;
        value = 0;
        do {
            const unsigned digit = *cursor++ - '0';
            if (value > limit / 10 || (value == limit / 10 && digit > limit % 10)) return false;
            value = value * 10 + digit;
        } while (*cursor >= '0' && *cursor <= '9');
        return true;
    }

    static bool parse_start(const char *stat, unsigned long long *start_time) {
        // comm 可含空格与括号，从最后一个 ')' 之后跳过第 3～21 字段。
        const char *cursor = strrchr(stat, ')');
        if (!cursor || cursor[1] != ' ') return invalid();
        cursor += 2;
        for (int field = 3; field < 22; ++field) {
            while (*cursor == ' ') ++cursor;
            if (!*cursor) return invalid();
            while (*cursor && *cursor != ' ') ++cursor;
        }
        while (*cursor == ' ') ++cursor;
        unsigned long long value;
        if (!decimal<ULLONG_MAX>(cursor, value) || !value || (*cursor && *cursor != ' ')) {
            return invalid();
        }
        errno = 0;
        *start_time = value;
        return true;
    }

    static bool parse_uid(const char *status, uid_t *uid) {
        const char *cursor = strstr(status, "\nUid:\t");
        if (!cursor) return invalid();
        cursor += sizeof("\nUid:\t") - 1;
        unsigned long long value;
        if (!decimal<INT_MAX>(cursor, value) || (*cursor != '\t' && *cursor != ' ')) {
            return invalid();
        }
        errno = 0;
        *uid = static_cast<uid_t>(value);
        return true;
    }
}

static bool read_process_start_time(pid_t pid, unsigned long long *start_time) {
    if (pid <= 0 || !start_time) return mount_identity::invalid();
    char stat[4096];
    return mount_identity::read_proc(pid, "stat", stat) && mount_identity::parse_start(stat, start_time);
}

static bool read_process_uid(pid_t pid, uid_t *uid) {
    if (pid <= 0 || !uid) return mount_identity::invalid();
    char status[4096];
    return mount_identity::read_proc(pid, "status", status) && mount_identity::parse_uid(status, uid);
}
