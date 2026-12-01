#ifndef MAAMEOW_BRIDGE_SHM_H
#define MAAMEOW_BRIDGE_SHM_H

#include <android/sharedmem.h>
#include <atomic>
#include <cstddef>
#include <cstdint>
#include <cstring>
#include <sys/mman.h>
#include <unistd.h>

namespace bridge_shm {

inline constexpr uint32_t kMagic = 0x4D414146u; // 'MAAF'
inline constexpr uint32_t kVersion = 3u;
inline constexpr int kSlotCount = 3;
inline constexpr size_t kCtrlPageSize = 4096u;
inline constexpr int64_t kBlankFrameCount = -1;

// 位于 4KB 独立读写共享控制页（shell 与 :maacore 均可原子读写）
struct alignas(64) BridgeCtrlPage {
    uint32_t magic;
    uint32_t version;
    uint32_t epoch;
    uint32_t width;
    uint32_t height;
    uint32_t stride;
    uint32_t slot_size;
    uint32_t slot_count;
    uint64_t session_nonce;

    // 真帧累计数（BlankFrame 不增）
    alignas(64) std::atomic<int64_t> frame_count;
    // 已落盘槽位（含黑帧）覆盖的真帧号
    alignas(64) std::atomic<int64_t> published_frame;
    // 最新已发布槽位：-1 表示尚无帧，0..2 表示可读槽位
    alignas(64) std::atomic<int32_t> latest_slot;
    // 各槽位状态：>0 真帧号，-1 黑帧，0 空
    alignas(64) std::atomic<int64_t> slot_frame[kSlotCount];
    // 远端 :maacore 当前锁定的槽位：-1 空闲，0..2 锁定中；:maacore 死亡时由 linkToDeath 强制清 -1
    alignas(64) std::atomic<int32_t> pinned_slot;
    // 当前共享会话是否活跃：0 表示正在释放/已拆
    alignas(64) std::atomic<int32_t> active;
};

static_assert(sizeof(BridgeCtrlPage) <= kCtrlPageSize, "BridgeCtrlPage must fit within 4KB");

inline constexpr size_t AlignSlotSize64(size_t raw_bgr_bytes) {
    return (raw_bgr_bytes + 63u) & ~size_t(63u);
}

// 读写双端共用的 SHM 映射生命周期管理
struct ShmMappedBuffers {
    uint8_t *pixels_base = nullptr;
    size_t pixels_total_size = 0;
    BridgeCtrlPage *ctrl = nullptr;
    int pixels_fd = -1;
    int ctrl_fd = -1;

    void UnmapAndClose() {
        if (ctrl && ctrl != MAP_FAILED) {
            munmap(ctrl, kCtrlPageSize);
        }
        if (pixels_base && pixels_base != MAP_FAILED) {
            munmap(pixels_base, pixels_total_size);
        }
        if (ctrl_fd >= 0) close(ctrl_fd);
        if (pixels_fd >= 0) close(pixels_fd);
        pixels_base = nullptr;
        pixels_total_size = 0;
        ctrl = nullptr;
        pixels_fd = -1;
        ctrl_fd = -1;
    }
};

// 接管 pixels_fd 与 ctrl_fd（失败时负责关闭），完成映射与写端像素区只读降权
inline bool MapShmPair(int pixels_fd,
                       size_t pixels_bytes,
                       bool writer_mode,
                       int ctrl_fd,
                       ShmMappedBuffers *out) {
    out->pixels_fd = pixels_fd;
    out->ctrl_fd = ctrl_fd;
    out->pixels_total_size = pixels_bytes;

    const int px_prot = writer_mode ? (PROT_READ | PROT_WRITE) : PROT_READ;
    void *px = mmap(nullptr, pixels_bytes, px_prot, MAP_SHARED, pixels_fd, 0);
    if (px == MAP_FAILED) {
        out->UnmapAndClose();
        return false;
    }
    out->pixels_base = static_cast<uint8_t *>(px);
    if (writer_mode) {
        // 写端已映射 RW，立即把底层 fd 降权为只读，后续传给 :maacore 的只读句柄无法改写像素页
        ASharedMemory_setProt(pixels_fd, PROT_READ);
    }

    void *ct = mmap(nullptr, kCtrlPageSize, PROT_READ | PROT_WRITE, MAP_SHARED, ctrl_fd, 0);
    if (ct == MAP_FAILED) {
        out->UnmapAndClose();
        return false;
    }
    out->ctrl = static_cast<BridgeCtrlPage *>(ct);
    return true;
}

inline void InitCtrlHeader(BridgeCtrlPage *ctrl,
                           uint32_t epoch,
                           uint32_t width,
                           uint32_t height,
                           uint32_t stride,
                           uint32_t slot_size,
                           uint64_t session_nonce) {
    std::memset(ctrl, 0, kCtrlPageSize);
    ctrl->magic = kMagic;
    ctrl->version = kVersion;
    ctrl->epoch = epoch;
    ctrl->width = width;
    ctrl->height = height;
    ctrl->stride = stride;
    ctrl->slot_size = slot_size;
    ctrl->slot_count = kSlotCount;
    ctrl->session_nonce = session_nonce;
    ctrl->frame_count.store(0, std::memory_order_relaxed);
    ctrl->published_frame.store(0, std::memory_order_relaxed);
    ctrl->latest_slot.store(-1, std::memory_order_relaxed);
    for (int i = 0; i < kSlotCount; ++i) {
        ctrl->slot_frame[i].store(0, std::memory_order_relaxed);
    }
    ctrl->pinned_slot.store(-1, std::memory_order_relaxed);
}

} // namespace bridge_shm

#endif // MAAMEOW_BRIDGE_SHM_H
