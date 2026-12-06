#ifndef MAAMEOW_WORKER_WIRE_H
#define MAAMEOW_WORKER_WIRE_H

#include "worker_proto.h"

#include <cstddef>
#include <cstdint>
#include <vector>

namespace maameow::wproto {

// 一条完整消息（续帧已合并，fd 以 fds 为准）；未取走的 fd 析构时关闭
struct Message {
    FrameHeader hdr{};
    std::vector<uint8_t> payload;
    std::vector<int> fds;

    Message() = default;
    Message(const Message &) = delete;
    Message &operator=(const Message &) = delete;
    Message(Message &&o) noexcept;
    Message &operator=(Message &&o) noexcept;
    ~Message();

    // 取走第 i 个 fd 的所有权，越界或已取走返回 -1
    int TakeFd(int32_t index);
    void CloseFds();
};

enum class RecvResult {
    kOk,
    kEof,   // 对端正常关闭（帧边界处）
    kError, // 读错误或协议错误，连接不可再用
};

// 发送一条消息：帧头单独 sendmsg 并只在帧头上挂 fd，fd 超过单帧上限时拆续帧
// 调用方负责同一 socket 上的发送串行化；fd 只借用不关闭
bool SendMessage(int sock, uint8_t type, uint8_t flags, uint32_t req_id, int32_t status,
                 const void *payload, size_t payload_len, const int *fds, size_t fd_count);

inline bool SendMessage(int sock, uint8_t type, uint8_t flags, uint32_t req_id, int32_t status,
                        const Writer &w) {
    return SendMessage(sock, type, flags, req_id, status, w.buf.data(), w.buf.size(),
                       w.fds.data(), w.fds.size());
}

// 读一条完整消息（含续帧）；接收的 fd 带 CLOEXEC
RecvResult RecvMessage(int sock, Message *out);

} // namespace maameow::wproto

#endif // MAAMEOW_WORKER_WIRE_H
