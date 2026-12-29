#pragma once

namespace bpf_hook {
    // REMOVE 必须交还系统。只有安装时且未开启专属目录记录，才需读取请求身份。
    template<typename Request>
    constexpr bool interceptBacking(int fd, bool recording, const Request *request) {
        return fd >= 0 && (recording || (request != nullptr && request->ctx.uid == 0));
    }
}
