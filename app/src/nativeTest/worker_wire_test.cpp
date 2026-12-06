#include "test_main.h"
#include "worker_wire.h"

#include <fcntl.h>
#include <sys/socket.h>
#include <sys/stat.h>
#include <thread>
#include <unistd.h>

using namespace maameow::wproto;

namespace {

struct Pair {
    int a = -1, b = -1;

    Pair() {
        int sv[2];
        if (socketpair(AF_UNIX, SOCK_STREAM | SOCK_CLOEXEC, 0, sv) == 0) {
            a = sv[0];
            b = sv[1];
        }
    }

    ~Pair() {
        if (a >= 0) close(a);
        if (b >= 0) close(b);
    }
};

ino_t Inode(int fd) {
    struct stat st{};
    return fstat(fd, &st) == 0 ? st.st_ino : 0;
}

bool IsOpen(int fd) { return fcntl(fd, F_GETFD) >= 0; }

// n 个 inode 互不相同的 fd（管道两端）
std::vector<int> MakeFds(size_t n) {
    std::vector<int> out;
    while (out.size() < n) {
        int p[2];
        if (pipe2(p, O_CLOEXEC) != 0) break;
        out.push_back(p[0]);
        if (out.size() < n) out.push_back(p[1]);
        else close(p[1]);
    }
    return out;
}

void CloseFds(std::vector<int> &fds) {
    for (int fd: fds) close(fd);
    fds.clear();
}

bool SameInodes(const std::vector<int> &sent, const std::vector<int> &got) {
    if (sent.size() != got.size()) return false;
    for (size_t i = 0; i < sent.size(); ++i) {
        if (Inode(sent[i]) != Inode(got[i]) || Inode(got[i]) == 0) return false;
    }
    return true;
}

void WriteRaw(int sock, const void *p, size_t n) {
    (void) send(sock, p, n, MSG_NOSIGNAL);
}

FrameHeader MakeHeader(uint8_t type, uint32_t payload_len, uint8_t fd_count) {
    FrameHeader h{};
    h.magic = kMagic;
    h.version = kVersion;
    h.type = type;
    h.payload_len = payload_len;
    h.fd_count = fd_count;
    return h;
}

} // namespace

TEST(writer_reader_roundtrip) {
    MountEntry m;
    m.kind = kFixed;
    m.role = kAsstSlot1;
    m.fd_index = 3;
    m.vpath = "/maa_vfs/userdir/debug/asst.log";
    m.extra_path = "";
    m.offset = 1ull << 40;
    m.length = 12345;
    const int32_t ids[] = {7, -1, 42};

    Writer w;
    w.u8(0xAB).i32(-5).u32(0xDEADBEEF).i64(-(1ll << 50)).u64(~0ull).boolean(true)
            .str("中文 json {}").str("").i32s(ids, 3).mount(m);

    Reader r(w.buf);
    CHECK(r.u8() == 0xAB);
    CHECK(r.i32() == -5);
    CHECK(r.u32() == 0xDEADBEEF);
    CHECK(r.i64() == (-(1ll << 50)));
    CHECK(r.u64() == ~0ull);
    CHECK(r.boolean());
    CHECK(r.str() == "中文 json {}");
    CHECK(r.str().empty());
    auto v = r.i32s();
    CHECK(v.size() == 3 && v[0] == 7 && v[1] == -1 && v[2] == 42);
    MountEntry got = r.mount();
    CHECK(got.kind == kFixed && got.role == kAsstSlot1 && got.fd_index == 3);
    CHECK(got.vpath == m.vpath && got.extra_path.empty());
    CHECK(got.offset == m.offset && got.length == m.length);
    CHECK(r.done());
}

TEST(reader_overflow_fails) {
    Writer w;
    w.u32(1000).raw("abc", 3); // 声称 1000 字节，实际 3 字节
    Reader r(w.buf);
    CHECK(r.str().empty());
    CHECK(!r.ok());
    CHECK(r.i32() == 0); // 失败后读出默认值

    Writer w2;
    w2.u32(0x40000000u); // i32s 数量溢出
    Reader r2(w2.buf);
    CHECK(r2.i32s().empty());
    CHECK(!r2.ok());

    Reader r3(nullptr, 0);
    (void) r3.u8();
    CHECK(!r3.ok());
}

TEST(writer_fd_index) {
    Writer w;
    w.fd(10).fd(-1).fd(11);
    CHECK(w.fds.size() == 2 && w.fds[0] == 10 && w.fds[1] == 11);
    Reader r(w.buf);
    CHECK(r.i32() == 0);
    CHECK(r.i32() == -1);
    CHECK(r.i32() == 1);
}

TEST(message_roundtrip_no_fd) {
    Pair p;
    Writer w;
    w.str("hello").i32(99);
    CHECK(SendMessage(p.a, kLoadResource, 0, 77, kOk, w));
    Message m;
    CHECK(RecvMessage(p.b, &m) == RecvResult::kOk);
    CHECK(m.hdr.type == kLoadResource && m.hdr.req_id == 77 && m.hdr.status == kOk);
    CHECK(m.fds.empty());
    Reader r(m.payload);
    CHECK(r.str() == "hello");
    CHECK(r.i32() == 99);
    CHECK(r.done());
}

TEST(adjacent_frames_with_fds) {
    Pair p;
    auto fa = MakeFds(2);
    auto fb = MakeFds(3);
    Writer wa, wb;
    wa.str("A");
    wb.str("B");
    CHECK(SendMessage(p.a, kAttachShm, 0, 1, kOk, wa.buf.data(), wa.buf.size(), fa.data(), fa.size()));
    CHECK(SendMessage(p.a, kMountLayers, 0, 2, kOk, wb.buf.data(), wb.buf.size(), fb.data(), fb.size()));

    Message ma, mb;
    CHECK(RecvMessage(p.b, &ma) == RecvResult::kOk);
    CHECK(RecvMessage(p.b, &mb) == RecvResult::kOk);
    CHECK(ma.hdr.req_id == 1 && Reader(ma.payload).str() == "A");
    CHECK(mb.hdr.req_id == 2 && Reader(mb.payload).str() == "B");
    CHECK(SameInodes(fa, ma.fds));
    CHECK(SameInodes(fb, mb.fds));
    for (int fd: mb.fds) CHECK((fcntl(fd, F_GETFD) & FD_CLOEXEC) != 0);
    CloseFds(fa);
    CloseFds(fb);
}

TEST(fds_split_over_frame_limit) {
    Pair p;
    auto fds = MakeFds(600);
    CHECK(fds.size() == 600);
    Writer w;
    w.str("many");
    std::thread sender([&] {
        SendMessage(p.a, kMountLayers, kFlagNoReply, 9, kOk, w.buf.data(), w.buf.size(),
                    fds.data(), fds.size());
        SendMessage(p.a, kPing, 0, 10, kOk, nullptr, 0, nullptr, 0);
    });
    Message m;
    CHECK(RecvMessage(p.b, &m) == RecvResult::kOk);
    CHECK(m.hdr.req_id == 9 && (m.hdr.flags & kFlagMore) == 0 && (m.hdr.flags & kFlagNoReply) != 0);
    CHECK(Reader(m.payload).str() == "many");
    CHECK(SameInodes(fds, m.fds));
    Message next;
    CHECK(RecvMessage(p.b, &next) == RecvResult::kOk);
    CHECK(next.hdr.type == kPing && next.hdr.req_id == 10 && next.fds.empty());
    sender.join();
    CloseFds(fds);
}

TEST(large_payload) {
    Pair p;
    std::vector<uint8_t> big(4u << 20);
    for (size_t i = 0; i < big.size(); ++i) big[i] = static_cast<uint8_t>(i * 131u);
    std::thread sender([&] {
        SendMessage(p.a, kEnsureLatestFrame, kFlagResponse, 3, kOk, big.data(), big.size(), nullptr, 0);
    });
    Message m;
    CHECK(RecvMessage(p.b, &m) == RecvResult::kOk);
    sender.join();
    CHECK(m.payload == big);
    CHECK(!SendMessage(p.a, 1, 0, 0, 0, big.data(), kMaxPayload + 1, nullptr, 0));
}

TEST(message_owns_fds) {
    Pair p;
    auto fds = MakeFds(2);
    CHECK(SendMessage(p.a, kAttachShm, 0, 1, kOk, nullptr, 0, fds.data(), fds.size()));
    int kept = -1, dropped = -1;
    {
        Message m;
        CHECK(RecvMessage(p.b, &m) == RecvResult::kOk);
        kept = m.TakeFd(0);
        CHECK(m.TakeFd(0) == -1);
        CHECK(m.TakeFd(5) == -1);
        dropped = m.fds[1];
    }
    CHECK(IsOpen(kept));
    CHECK(!IsOpen(dropped));
    close(kept);
    CloseFds(fds);
}

TEST(clean_eof) {
    Pair p;
    close(p.a);
    p.a = -1;
    Message m;
    CHECK(RecvMessage(p.b, &m) == RecvResult::kEof);
}

TEST(eof_mid_header) {
    Pair p;
    FrameHeader h = MakeHeader(kPing, 0, 0);
    WriteRaw(p.a, &h, 10);
    close(p.a);
    p.a = -1;
    Message m;
    CHECK(RecvMessage(p.b, &m) == RecvResult::kError);
}

TEST(eof_mid_payload) {
    Pair p;
    FrameHeader h = MakeHeader(kPing, 100, 0);
    WriteRaw(p.a, &h, sizeof(h));
    WriteRaw(p.a, "xx", 2);
    close(p.a);
    p.a = -1;
    Message m;
    CHECK(RecvMessage(p.b, &m) == RecvResult::kError);
}

TEST(bad_magic) {
    Pair p;
    FrameHeader h = MakeHeader(kPing, 0, 0);
    h.magic = 0x12345678;
    WriteRaw(p.a, &h, sizeof(h));
    Message m;
    CHECK(RecvMessage(p.b, &m) == RecvResult::kError);
}

TEST(bad_version) {
    Pair p;
    FrameHeader h = MakeHeader(kPing, 0, 0);
    h.version = kVersion + 1;
    WriteRaw(p.a, &h, sizeof(h));
    Message m;
    CHECK(RecvMessage(p.b, &m) == RecvResult::kError);
}

TEST(payload_too_large) {
    Pair p;
    FrameHeader h = MakeHeader(kPing, kMaxPayload + 1, 0);
    WriteRaw(p.a, &h, sizeof(h));
    Message m;
    CHECK(RecvMessage(p.b, &m) == RecvResult::kError);
}

TEST(fd_count_mismatch) {
    Pair p;
    FrameHeader h = MakeHeader(kAttachShm, 0, 2); // 声称 2 个 fd，实际 0 个
    WriteRaw(p.a, &h, sizeof(h));
    Message m;
    CHECK(RecvMessage(p.b, &m) == RecvResult::kError);
}

TEST(broken_continuation) {
    Pair p;
    FrameHeader h = MakeHeader(kMountLayers, 0, 0);
    h.flags = kFlagMore;
    h.req_id = 5;
    WriteRaw(p.a, &h, sizeof(h));
    FrameHeader cont = MakeHeader(kMountLayers, 0, 0);
    cont.req_id = 6; // 续帧 req_id 不一致
    WriteRaw(p.a, &cont, sizeof(cont));
    Message m;
    CHECK(RecvMessage(p.b, &m) == RecvResult::kError);
}

TEST(send_to_closed_peer) {
    Pair p;
    close(p.b);
    p.b = -1;
    CHECK(!SendMessage(p.a, kPing, 0, 1, kOk, nullptr, 0, nullptr, 0)); // 无 SIGPIPE
}

TEST_MAIN()
