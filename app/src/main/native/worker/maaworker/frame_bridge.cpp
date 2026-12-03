#include "frame_bridge.h"

#include "bridge.h"
#include "bridge_shm.h"
#include "wlog.h"
#include "worker_wire.h"

#include <cerrno>
#include <climits>
#include <memory>
#include <mutex>
#include <sys/mman.h>
#include <unistd.h>

namespace maameow::frame {

namespace {

struct MappedShm {
    uint64_t session_nonce = 0;
    int epoch = 0;
    int width = 0;
    int height = 0;
    int stride = 0;
    size_t slot_size = 0;
    bridge_shm::ShmMappedBuffers mem{};

    // 进程内引用计数：并发 GetLockedPixels 复用同一槽位，不互相覆盖 pinned_slot
    std::mutex pin_mu;
    int32_t local_pinned_slot = -1;
    int32_t local_pin_refs = 0;

    ~MappedShm() { mem.UnmapAndClose(); }
};

struct ActiveFrameLock {
    std::shared_ptr<MappedShm> shm;
    int slot = -1;
};

std::mutex g_shm_mu;
std::shared_ptr<MappedShm> g_current;

// ── bridge socket：请求串行，一问一答 ──
std::mutex g_bridge_mu;
uint32_t g_bridge_seq = 0;

int32_t BridgeCall(uint8_t type, const wproto::Writer &w, wproto::Message *resp) {
    std::lock_guard lock(g_bridge_mu);
    const uint32_t id = ++g_bridge_seq;
    if (!wproto::SendMessage(wproto::kFdBridge, type, 0, id, 0, w)) return wproto::kWorkerGone;
    for (;;) {
        wproto::Message m;
        if (wproto::RecvMessage(wproto::kFdBridge, &m) != wproto::RecvResult::kOk) return wproto::kWorkerGone;
        if (!(m.hdr.flags & wproto::kFlagResponse) || m.hdr.req_id != id) continue;
        const int32_t status = m.hdr.status;
        if (resp) *resp = std::move(m);
        return status;
    }
}

bool RequestLatestFrame() {
    wproto::Message resp;
    if (BridgeCall(wproto::kEnsureLatestFrame, {}, &resp) != wproto::kOk) return false;
    wproto::Reader r(resp.payload);
    return r.boolean() && r.ok();
}

} // namespace

bool AttachShm(int pixels_fd, int ctrl_fd) {
    auto mapped = std::make_shared<MappedShm>();
    mapped->mem.pixels_fd = pixels_fd;
    mapped->mem.ctrl_fd = ctrl_fd;
    if (pixels_fd < 0 || ctrl_fd < 0) return false;

    void *ct = mmap(nullptr, bridge_shm::kCtrlPageSize, PROT_READ | PROT_WRITE, MAP_SHARED, ctrl_fd, 0);
    if (ct == MAP_FAILED) {
        WLOGE("AttachShm: mmap ctrl errno=%d", errno);
        return false;
    }
    auto *ctrl = static_cast<bridge_shm::BridgeCtrlPage *>(ct);
    mapped->mem.ctrl = ctrl;

    const uint32_t epoch = ctrl->epoch, width = ctrl->width, height = ctrl->height;
    const uint32_t stride = ctrl->stride, slot = ctrl->slot_size;
    const uint64_t nonce = ctrl->session_nonce;
    if (ctrl->magic != bridge_shm::kMagic || ctrl->version != bridge_shm::kVersion ||
        ctrl->slot_count != static_cast<uint32_t>(bridge_shm::kSlotCount) || nonce == 0 ||
        epoch == 0 || epoch > INT_MAX || width == 0 || width > INT_MAX / 3 ||
        height == 0 || height > INT_MAX || stride == 0 || stride > INT_MAX || slot == 0) {
        WLOGE("AttachShm: bad ctrl header magic=0x%x epoch=%u %ux%u", ctrl->magic, epoch, width, height);
        return false;
    }
    const size_t stride_sz = stride, height_sz = height, slot_sz = slot;
    if (stride_sz < static_cast<size_t>(width) * 3u || height_sz > SIZE_MAX / stride_sz ||
        slot_sz < stride_sz * height_sz || stride_sz * height_sz > UINT32_MAX ||
        slot_sz > SIZE_MAX / bridge_shm::kSlotCount) {
        WLOGE("AttachShm: bad geometry %ux%u stride=%u slot=%u", width, height, stride, slot);
        return false;
    }
    const size_t pixels_bytes = slot_sz * bridge_shm::kSlotCount;
    void *px = mmap(nullptr, pixels_bytes, PROT_READ, MAP_SHARED, pixels_fd, 0);
    if (px == MAP_FAILED) {
        WLOGE("AttachShm: mmap pixels %zu errno=%d", pixels_bytes, errno);
        return false;
    }
    mapped->mem.pixels_base = static_cast<uint8_t *>(px);
    mapped->mem.pixels_total_size = pixels_bytes;
    mapped->epoch = static_cast<int>(epoch);
    mapped->width = static_cast<int>(width);
    mapped->height = static_cast<int>(height);
    mapped->stride = static_cast<int>(stride);
    mapped->slot_size = slot_sz;
    mapped->session_nonce = nonce;

    std::lock_guard lock(g_shm_mu);
    if (g_current && g_current->session_nonce == nonce && g_current->epoch == mapped->epoch) return true;
    if (g_current && g_current->session_nonce == nonce && g_current->epoch > mapped->epoch &&
        g_current->mem.ctrl && g_current->mem.ctrl->active.load(std::memory_order_acquire) != 0) {
        return false; // 同会话乱序到达的旧 epoch
    }
    g_current = std::move(mapped);
    WLOGI("AttachShm nonce=%llx epoch=%u %ux%u", static_cast<unsigned long long>(nonce), epoch, width, height);
    return true;
}

void DetachShm(int epoch) {
    std::lock_guard lock(g_shm_mu);
    if (g_current && (epoch < 0 || g_current->epoch == epoch)) {
        g_current.reset();
        WLOGI("DetachShm epoch=%d", epoch);
    }
}

} // namespace maameow::frame

using maameow::frame::ActiveFrameLock;
using maameow::frame::MappedShm;
namespace frame_ns = maameow::frame;
namespace wproto = maameow::wproto;

extern "C" {

BRIDGE_API FrameInfo GetLockedPixels(void) {
    FrameInfo result = {};
    std::shared_ptr<MappedShm> shm;
    {
        std::lock_guard lock(frame_ns::g_shm_mu);
        shm = frame_ns::g_current;
    }
    if (!shm || !shm->mem.ctrl || !shm->mem.pixels_base) return result;
    auto *ctrl = shm->mem.ctrl;
    if (ctrl->active.load(std::memory_order_acquire) == 0) return result;

    const int64_t arrived = ctrl->frame_count.load(std::memory_order_acquire);
    const int64_t published = ctrl->published_frame.load(std::memory_order_acquire);
    if (arrived > 0 && published < arrived) {
        frame_ns::RequestLatestFrame();
        std::lock_guard lock(frame_ns::g_shm_mu);
        shm = frame_ns::g_current;
        if (!shm || !shm->mem.ctrl || !shm->mem.pixels_base) return result;
        ctrl = shm->mem.ctrl;
    }

    std::lock_guard pin_lock(shm->pin_mu);
    if (ctrl->active.load(std::memory_order_acquire) == 0) return result;
    int32_t idx = -1;
    if (shm->local_pin_refs > 0 && shm->local_pinned_slot >= 0) {
        idx = shm->local_pinned_slot;
        shm->local_pin_refs++;
    } else {
        for (int attempt = 0; attempt < 4; ++attempt) {
            const int32_t cand = ctrl->latest_slot.load(std::memory_order_acquire);
            if (cand < 0 || cand >= bridge_shm::kSlotCount) return result;
            // seq_cst：锁定后再确认 latest_slot 与会话活跃，防写端并发覆写
            ctrl->pinned_slot.store(cand, std::memory_order_seq_cst);
            if (ctrl->active.load(std::memory_order_acquire) == 0 ||
                ctrl->latest_slot.load(std::memory_order_seq_cst) != cand) {
                ctrl->pinned_slot.store(-1, std::memory_order_release);
                continue;
            }
            if (ctrl->slot_frame[cand].load(std::memory_order_acquire) == 0) {
                ctrl->pinned_slot.store(-1, std::memory_order_release);
                return result;
            }
            idx = cand;
            shm->local_pinned_slot = idx;
            shm->local_pin_refs = 1;
            break;
        }
        if (idx < 0) return result;
    }

    result.width = static_cast<uint32_t>(shm->width);
    result.height = static_cast<uint32_t>(shm->height);
    result.stride = static_cast<uint32_t>(shm->stride);
    result.length = static_cast<uint32_t>(static_cast<size_t>(shm->stride) * shm->height);
    result.data = shm->mem.pixels_base + static_cast<size_t>(idx) * shm->slot_size;
    result.frame_ref = new ActiveFrameLock{shm, idx};
    return result;
}

BRIDGE_API int UnlockPixels(FrameInfo info) {
    if (!info.frame_ref) return 0;
    auto *token = static_cast<ActiveFrameLock *>(info.frame_ref);
    if (auto &shm = token->shm) {
        std::lock_guard pin_lock(shm->pin_mu);
        if (shm->local_pin_refs > 0 && --shm->local_pin_refs == 0) {
            int32_t expected = shm->local_pinned_slot;
            shm->local_pinned_slot = -1;
            if (shm->mem.ctrl && expected >= 0) {
                shm->mem.ctrl->pinned_slot.compare_exchange_strong(
                        expected, -1, std::memory_order_release, std::memory_order_relaxed);
            }
        }
    }
    delete token;
    return 0;
}

BRIDGE_API int DispatchInputMessage(MethodParam param) {
    wproto::Writer w;
    uint8_t type;
    switch (param.method) {
        case TOUCH_DOWN:
        case TOUCH_MOVE:
        case TOUCH_UP:
            type = wproto::kTouch;
            w.u8(param.method == TOUCH_DOWN ? wproto::kDown : param.method == TOUCH_MOVE ? wproto::kMove : wproto::kUp)
                    .i32(param.args.touch.p.x).i32(param.args.touch.p.y)
                    .i32(param.args.touch.contact).i32(param.display_id);
            break;
        case KEY_DOWN:
        case KEY_UP:
            type = wproto::kKey;
            w.u8(param.method == KEY_DOWN ? wproto::kDown : wproto::kUp)
                    .i32(param.args.key.key_code).i32(param.display_id);
            break;
        case START_GAME: {
            const char *pkg = param.args.start_game.package_name;
            if (!pkg) return -1;
            type = wproto::kStartApp;
            w.str(pkg).i32(param.display_id).boolean(param.args.start_game.force_stop != 0);
            break;
        }
        default:
            return 0;
    }
    return frame_ns::BridgeCall(type, w, nullptr) == wproto::kOk ? 0 : -1;
}

} // extern "C"
