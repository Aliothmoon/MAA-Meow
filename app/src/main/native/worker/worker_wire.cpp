#include "worker_wire.h"

#include <algorithm>
#include <cerrno>
#include <sys/socket.h>
#include <unistd.h>

namespace maameow::wproto {

Message::Message(Message &&o) noexcept
        : hdr(o.hdr), payload(std::move(o.payload)), fds(std::move(o.fds)) {
    o.fds.clear();
}

Message &Message::operator=(Message &&o) noexcept {
    if (this != &o) {
        CloseFds();
        hdr = o.hdr;
        payload = std::move(o.payload);
        fds = std::move(o.fds);
        o.fds.clear();
    }
    return *this;
}

Message::~Message() { CloseFds(); }

int Message::TakeFd(int32_t index) {
    if (index < 0 || static_cast<size_t>(index) >= fds.size()) return -1;
    const int fd = fds[index];
    fds[index] = -1;
    return fd;
}

void Message::CloseFds() {
    for (int fd: fds) {
        if (fd >= 0) close(fd);
    }
    fds.clear();
}

namespace {

bool SendAll(int sock, const uint8_t *p, size_t n) {
    while (n > 0) {
        const ssize_t w = send(sock, p, n, MSG_NOSIGNAL);
        if (w < 0) {
            if (errno == EINTR) continue;
            return false;
        }
        p += w;
        n -= static_cast<size_t>(w);
    }
    return true;
}

bool SendFrame(int sock, const FrameHeader &hdr, const int *fds, size_t fd_count) {
    iovec iov{const_cast<FrameHeader *>(&hdr), sizeof(hdr)};
    msghdr msg{};
    msg.msg_iov = &iov;
    msg.msg_iovlen = 1;
    alignas(cmsghdr) char cbuf[CMSG_SPACE(sizeof(int) * kMaxFdsPerFrame)];
    if (fd_count > 0) {
        const size_t len = sizeof(int) * fd_count;
        msg.msg_control = cbuf;
        msg.msg_controllen = CMSG_SPACE(len);
        cmsghdr *cm = CMSG_FIRSTHDR(&msg);
        cm->cmsg_level = SOL_SOCKET;
        cm->cmsg_type = SCM_RIGHTS;
        cm->cmsg_len = CMSG_LEN(len);
        std::memcpy(CMSG_DATA(cm), fds, len);
    }
    ssize_t w;
    do {
        w = sendmsg(sock, &msg, MSG_NOSIGNAL);
    } while (w < 0 && errno == EINTR);
    if (w <= 0) return false;
    // 余下帧头字节不再带 fd
    const auto *p = reinterpret_cast<const uint8_t *>(&hdr);
    return SendAll(sock, p + w, sizeof(hdr) - static_cast<size_t>(w));
}

void CloseAll(std::vector<int> &fds) {
    for (int fd: fds) {
        if (fd >= 0) close(fd);
    }
    fds.clear();
}

// 恰好读满一个帧头；fd 追加到 fds。返回 kEof 仅当一个字节都没读到
RecvResult RecvHeader(int sock, FrameHeader *hdr, std::vector<int> &fds) {
    auto *dst = reinterpret_cast<uint8_t *>(hdr);
    size_t got = 0;
    size_t fd_got = 0;
    alignas(cmsghdr) char cbuf[CMSG_SPACE(sizeof(int) * kMaxFdsPerFrame)];
    while (got < sizeof(*hdr)) {
        iovec iov{dst + got, sizeof(*hdr) - got};
        msghdr msg{};
        msg.msg_iov = &iov;
        msg.msg_iovlen = 1;
        msg.msg_control = cbuf;
        msg.msg_controllen = sizeof(cbuf);
        const ssize_t r = recvmsg(sock, &msg, MSG_CMSG_CLOEXEC);
        if (r < 0) {
            if (errno == EINTR) continue;
            return RecvResult::kError;
        }
        for (cmsghdr *cm = CMSG_FIRSTHDR(&msg); cm; cm = CMSG_NXTHDR(&msg, cm)) {
            if (cm->cmsg_level != SOL_SOCKET || cm->cmsg_type != SCM_RIGHTS) continue;
            const size_t n = (cm->cmsg_len - CMSG_LEN(0)) / sizeof(int);
            const auto *data = reinterpret_cast<const int *>(CMSG_DATA(cm));
            for (size_t i = 0; i < n; ++i) {
                int fd;
                std::memcpy(&fd, data + i, sizeof(int));
                fds.push_back(fd);
                ++fd_got;
            }
        }
        if (r == 0) return got == 0 && fd_got == 0 ? RecvResult::kEof : RecvResult::kError;
        if (msg.msg_flags & MSG_CTRUNC) return RecvResult::kError;
        got += static_cast<size_t>(r);
    }
    if (hdr->magic != kMagic || hdr->version != kVersion ||
        hdr->payload_len > kMaxPayload || hdr->fd_count > kMaxFdsPerFrame ||
        fd_got != hdr->fd_count) {
        return RecvResult::kError;
    }
    return RecvResult::kOk;
}

bool RecvAll(int sock, uint8_t *p, size_t n) {
    while (n > 0) {
        const ssize_t r = recv(sock, p, n, 0);
        if (r < 0) {
            if (errno == EINTR) continue;
            return false;
        }
        if (r == 0) return false;
        p += r;
        n -= static_cast<size_t>(r);
    }
    return true;
}

} // namespace

bool SendMessage(int sock, uint8_t type, uint8_t flags, uint32_t req_id, int32_t status,
                 const void *payload, size_t payload_len, const int *fds, size_t fd_count) {
    if (payload_len > kMaxPayload) return false;
    FrameHeader hdr{};
    hdr.magic = kMagic;
    hdr.version = kVersion;
    hdr.type = type;
    hdr.req_id = req_id;
    hdr.status = status;

    size_t sent_fds = std::min(fd_count, kMaxFdsPerFrame);
    hdr.flags = static_cast<uint8_t>((flags & ~kFlagMore) | (sent_fds < fd_count ? kFlagMore : 0));
    hdr.payload_len = static_cast<uint32_t>(payload_len);
    hdr.fd_count = static_cast<uint8_t>(sent_fds);
    if (!SendFrame(sock, hdr, fds, sent_fds)) return false;
    if (!SendAll(sock, static_cast<const uint8_t *>(payload), payload_len)) return false;

    // 续帧：同 type / req_id，只带 fd
    while (sent_fds < fd_count) {
        const size_t n = std::min(fd_count - sent_fds, kMaxFdsPerFrame);
        hdr.payload_len = 0;
        hdr.fd_count = static_cast<uint8_t>(n);
        hdr.flags = static_cast<uint8_t>(
                (flags & ~kFlagMore) | (sent_fds + n < fd_count ? kFlagMore : 0));
        if (!SendFrame(sock, hdr, fds + sent_fds, n)) return false;
        sent_fds += n;
    }
    return true;
}

RecvResult RecvMessage(int sock, Message *out) {
    out->CloseFds();
    out->payload.clear();
    std::vector<int> fds;
    FrameHeader hdr{};
    RecvResult r = RecvHeader(sock, &hdr, fds);
    if (r != RecvResult::kOk) {
        CloseAll(fds);
        return r;
    }
    std::vector<uint8_t> payload(hdr.payload_len);
    if (hdr.payload_len > 0 && !RecvAll(sock, payload.data(), payload.size())) {
        CloseAll(fds);
        return RecvResult::kError;
    }
    while (hdr.flags & kFlagMore) {
        FrameHeader cont{};
        if (RecvHeader(sock, &cont, fds) != RecvResult::kOk ||
            cont.type != hdr.type || cont.req_id != hdr.req_id || cont.payload_len != 0) {
            CloseAll(fds);
            return RecvResult::kError;
        }
        hdr.flags = cont.flags;
    }
    out->hdr = hdr;
    out->payload = std::move(payload);
    out->fds = std::move(fds);
    return RecvResult::kOk;
}

} // namespace maameow::wproto
