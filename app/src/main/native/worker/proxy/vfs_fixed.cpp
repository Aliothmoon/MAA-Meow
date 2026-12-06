#include "vfs_fixed.h"

#include "worker_proto.h"

#include <android/log.h>
#include <atomic>
#include <cerrno>
#include <cstring>
#include <unistd.h>
#include <zlib.h>

namespace maameow::vfs::fixed {

namespace {

struct Name {
    char s[256];
    std::atomic<uint32_t> len{0}; // 0 表示未设置；先写 s 再 release 发布长度
};

Name g_asst_name[2];
Name g_crash_name;
std::atomic<int> g_slot_fd[2] = {-1, -1};
std::atomic<int> g_ctl_fd{-1};
std::atomic<int> g_crash_fd{-1};
std::atomic<int> g_current{0};
std::atomic<uint32_t> g_gen{0};

void SetName(Name &n, std::string_view v) {
    if (v.size() >= sizeof(n.s)) return;
    n.len.store(0, std::memory_order_release);
    std::memcpy(n.s, v.data(), v.size());
    n.s[v.size()] = '\0';
    n.len.store(static_cast<uint32_t>(v.size()), std::memory_order_release);
}

bool NameIs(const Name &n, std::string_view v) {
    const uint32_t len = n.len.load(std::memory_order_acquire);
    return len != 0 && len == v.size() && std::memcmp(n.s, v.data(), len) == 0;
}

void ReplaceFd(std::atomic<int> &slot, int fd) {
    const int old = slot.exchange(fd, std::memory_order_acq_rel);
    if (old >= 0 && old != fd) close(old);
}

uint32_t CtlCrc(const wproto::AsstCtl &c) {
    return static_cast<uint32_t>(crc32(0L, reinterpret_cast<const Bytef *>(&c),
                                       offsetof(wproto::AsstCtl, crc32)));
}

void WriteCtl(uint32_t gen, int current) {
    const int fd = g_ctl_fd.load(std::memory_order_acquire);
    if (fd < 0) return;
    wproto::AsstCtl c{};
    c.magic = wproto::kAsstCtlMagic;
    c.gen = gen;
    c.current = static_cast<uint32_t>(current);
    c.crc32 = CtlCrc(c);
    if (pwrite(fd, &c, sizeof(c), 0) != static_cast<ssize_t>(sizeof(c))) {
        __android_log_print(ANDROID_LOG_WARN, "MaaWorkerVfs", "write asst.ctl gen=%u failed errno=%d", gen, errno);
    }
}

} // namespace

void SetAsstSlot(int slot, int fd, std::string_view vpath) {
    if (slot != 0 && slot != 1) {
        if (fd >= 0) close(fd);
        return;
    }
    SetName(g_asst_name[slot], vpath);
    ReplaceFd(g_slot_fd[slot], fd);
}

void SetAsstCtl(int fd) {
    ReplaceFd(g_ctl_fd, fd);
    wproto::AsstCtl c{};
    if (pread(fd, &c, sizeof(c), 0) == static_cast<ssize_t>(sizeof(c)) &&
        c.magic == wproto::kAsstCtlMagic && c.crc32 == CtlCrc(c) && c.current <= 1) {
        g_gen.store(c.gen, std::memory_order_release);
        g_current.store(static_cast<int>(c.current), std::memory_order_release);
        return;
    }
    g_gen.store(0, std::memory_order_release);
    g_current.store(0, std::memory_order_release);
    WriteCtl(0, 0);
}

void SetCrash(int fd, std::string_view vpath) {
    SetName(g_crash_name, vpath);
    ReplaceFd(g_crash_fd, fd);
}

Target Match(std::string_view norm_vpath) {
    if (NameIs(g_asst_name[0], norm_vpath)) return kAsstCurrent;
    if (NameIs(g_asst_name[1], norm_vpath)) return kAsstBak;
    if (NameIs(g_crash_name, norm_vpath)) return kCrash;
    return kNone;
}

int Fd(Target t) {
    const int cur = g_current.load(std::memory_order_acquire);
    switch (t) {
        case kAsstCurrent:
            return g_slot_fd[cur].load(std::memory_order_acquire);
        case kAsstBak:
            return g_slot_fd[1 - cur].load(std::memory_order_acquire);
        case kCrash:
            return g_crash_fd.load(std::memory_order_acquire);
        default:
            return -1;
    }
}

int RotateAsst() {
    const int cur = g_current.load(std::memory_order_acquire);
    const int next = 1 - cur;
    const int fd = g_slot_fd[next].load(std::memory_order_acquire);
    if (fd < 0) {
        errno = EIO;
        return -1;
    }
    // 不清空的话重开后 file_size 立刻超过阈值，每写一行都会再轮转
    if (ftruncate(fd, 0) != 0) return -1;
    lseek(fd, 0, SEEK_SET);
    g_current.store(next, std::memory_order_release);
    const uint32_t gen = g_gen.fetch_add(1, std::memory_order_acq_rel) + 1;
    WriteCtl(gen, next);
    return 0;
}

uint32_t Generation() { return g_gen.load(std::memory_order_acquire); }

int CurrentSlot() { return g_current.load(std::memory_order_acquire); }


} // namespace maameow::vfs::fixed
