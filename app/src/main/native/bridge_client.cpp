#include "bridge.h"
#include "bridge_input.h"
#include "bridge_internal.h"
#include "bridge_shm.h"

#include <android/sharedmem.h>
#include <atomic>
#include <climits>
#include <cstdint>
#include <cstring>
#include <fcntl.h>
#include <memory>
#include <mutex>
#include <sys/mman.h>
#include <unistd.h>

namespace {

struct MappedShm {
    uint64_t session_nonce = 0;
    int epoch = 0;
    int width = 0;
    int height = 0;
    int stride = 0;
    size_t slot_size = 0;
    bridge_shm::ShmMappedBuffers mem{};

    // 进程内引用计数：保护标量 pinned_slot 不被并发 GetLockedPixels 覆盖，且跨 epoch 互不干扰
    std::mutex pin_mu;
    int32_t local_pinned_slot = -1;
    int32_t local_pin_refs = 0;

    ~MappedShm() {
        mem.UnmapAndClose();
    }
};

struct ActiveFrameLock {
    std::shared_ptr<MappedShm> shm;
    int slot = -1;
};

std::mutex g_shm_mu;
std::shared_ptr<MappedShm> g_current_shm;

jintArray nativeCreateShmPair(JNIEnv *env, jclass, jlong pixelsBytes, jint ctrlBytes) {
    if (pixelsBytes <= 0 || static_cast<uint64_t>(pixelsBytes) > SIZE_MAX || ctrlBytes <= 0) {
        return nullptr;
    }
    int pfd = ASharedMemory_create("maameow_fb_px", static_cast<size_t>(pixelsBytes));
    if (pfd < 0) {
        LOGE("BridgeClient: ASharedMemory_create(px, %lld) failed errno=%d",
             static_cast<long long>(pixelsBytes), errno);
        return nullptr;
    }
    int cfd = ASharedMemory_create("maameow_fb_ctrl", static_cast<size_t>(ctrlBytes));
    if (cfd < 0) {
        LOGE("BridgeClient: ASharedMemory_create(ctrl, %d) failed errno=%d", ctrlBytes, errno);
        close(pfd);
        return nullptr;
    }
    fcntl(pfd, F_SETFD, FD_CLOEXEC);
    fcntl(cfd, F_SETFD, FD_CLOEXEC);
    jintArray out = env->NewIntArray(2);
    if (!out) {
        close(pfd);
        close(cfd);
        return nullptr;
    }
    jint vals[2] = {pfd, cfd};
    env->SetIntArrayRegion(out, 0, 2, vals);
    return out;
}

jboolean nativeAttachShm(JNIEnv *, jclass, jint pixelsFd, jint ctrlFd) {
    if (pixelsFd < 0 || ctrlFd < 0) {
        LOGE("BridgeClient: invalid shm fds pixels=%d ctrl=%d", pixelsFd, ctrlFd);
        return JNI_FALSE;
    }

    int pfd = fcntl(pixelsFd, F_DUPFD_CLOEXEC, 0);
    int cfd = fcntl(ctrlFd, F_DUPFD_CLOEXEC, 0);
    if (pfd < 0 || cfd < 0) {
        if (pfd >= 0) close(pfd);
        if (cfd >= 0) close(cfd);
        LOGE("BridgeClient: dup shm fds failed");
        return JNI_FALSE;
    }

    auto mapped = std::make_shared<MappedShm>();
    mapped->mem.pixels_fd = pfd;
    mapped->mem.ctrl_fd = cfd;

    // 先映射 4KB 控制页读取元数据并校验，再按 slot_size * kSlotCount 映射只读像素区
    void *ct = mmap(nullptr, bridge_shm::kCtrlPageSize, PROT_READ | PROT_WRITE, MAP_SHARED, cfd, 0);
    if (ct == MAP_FAILED) {
        LOGE("BridgeClient: mmap ctrl failed errno=%d", errno);
        return JNI_FALSE;
    }
    auto *ctrl = static_cast<bridge_shm::BridgeCtrlPage *>(ct);
    mapped->mem.ctrl = ctrl;

    const uint32_t epochU = ctrl->epoch;
    const uint32_t widthU = ctrl->width;
    const uint32_t heightU = ctrl->height;
    const uint32_t strideU = ctrl->stride;
    const uint32_t slotSizeU = ctrl->slot_size;
    const uint64_t nonce = ctrl->session_nonce;
    if (ctrl->magic != bridge_shm::kMagic ||
        ctrl->version != bridge_shm::kVersion ||
        ctrl->slot_count != static_cast<uint32_t>(bridge_shm::kSlotCount) ||
        nonce == 0 ||
        epochU == 0 || epochU > static_cast<uint32_t>(INT_MAX) ||
        widthU == 0 || widthU > static_cast<uint32_t>(INT_MAX / 3) ||
        heightU == 0 || heightU > static_cast<uint32_t>(INT_MAX) ||
        strideU == 0 || strideU > static_cast<uint32_t>(INT_MAX) ||
        slotSizeU == 0) {
        LOGE("BridgeClient: invalid ctrl header magic=0x%x ver=%u epoch=%u %ux%u stride=%u slot=%u",
             ctrl->magic, ctrl->version, epochU, widthU, heightU, strideU, slotSizeU);
        return JNI_FALSE;
    }

    const size_t minStride = static_cast<size_t>(widthU) * 3u;
    const size_t strideSz = static_cast<size_t>(strideU);
    const size_t heightSz = static_cast<size_t>(heightU);
    const size_t slotSz = static_cast<size_t>(slotSizeU);
    if (strideSz < minStride ||
        heightSz > SIZE_MAX / strideSz ||
        slotSz < strideSz * heightSz ||
        strideSz * heightSz > UINT32_MAX ||
        slotSz > SIZE_MAX / bridge_shm::kSlotCount) {
        LOGE("BridgeClient: shm geometry overflow/mismatch %ux%u stride=%u slot=%u",
             widthU, heightU, strideU, slotSizeU);
        return JNI_FALSE;
    }

    const size_t pixelsBytes = slotSz * bridge_shm::kSlotCount;
    void *px = mmap(nullptr, pixelsBytes, PROT_READ, MAP_SHARED, pfd, 0);
    if (px == MAP_FAILED) {
        LOGE("BridgeClient: mmap pixels failed bytes=%zu errno=%d", pixelsBytes, errno);
        return JNI_FALSE;
    }
    mapped->mem.pixels_base = static_cast<uint8_t *>(px);
    mapped->mem.pixels_total_size = pixelsBytes;

    const int epoch = static_cast<int>(epochU);
    mapped->epoch = epoch;
    mapped->width = static_cast<int>(widthU);
    mapped->height = static_cast<int>(heightU);
    mapped->stride = static_cast<int>(strideU);
    mapped->slot_size = slotSz;
    mapped->session_nonce = nonce;

    {
        std::lock_guard lock(g_shm_mu);
        // 同一块共享内存的重推保留原映射，换新映射会让两份 local_pin_refs 互相覆盖 pinned_slot
        if (g_current_shm &&
            g_current_shm->session_nonce == nonce &&
            g_current_shm->epoch == epoch) {
            return JNI_TRUE;
        }
        if (g_current_shm &&
            g_current_shm->session_nonce == nonce &&
            g_current_shm->epoch > epoch &&
            g_current_shm->mem.ctrl &&
            g_current_shm->mem.ctrl->active.load(std::memory_order_acquire) != 0) {
            // 仅拒绝同会话乱序到达的旧 epoch；换了新特权进程（nonce 变化）直接替换
            return JNI_FALSE;
        }
        g_current_shm = std::move(mapped);
    }
    LOGI("BridgeClient: attached shm nonce=%llx epoch=%d %ux%u slot=%u",
         static_cast<unsigned long long>(nonce), epoch, widthU, heightU, slotSizeU);
    return JNI_TRUE;
}

void nativeDetachShm(JNIEnv *, jclass, jint epoch) {
    std::lock_guard lock(g_shm_mu);
    if (g_current_shm && (epoch < 0 || g_current_shm->epoch == epoch)) {
        g_current_shm.reset();
        LOGI("BridgeClient: detached shm epoch=%d", epoch);
    }
}

static JNINativeMethod gClientMethods[] = {
        {"nativeCreateShmPair", "(JI)[I",     reinterpret_cast<void *>(nativeCreateShmPair)},
        {"nativeAttachShm",     "(II)Z",      reinterpret_cast<void *>(nativeAttachShm)},
        {"nativeDetachShm",     "(I)V",       reinterpret_cast<void *>(nativeDetachShm)},
};

static constexpr char kBridgeClientClass[] = "com/aliothmoon/maameow/bridge/BridgeClientLib";
static constexpr char kBridgeClientDriverClass[] = "com/aliothmoon/maameow/core/BridgeClientDriver";

} // namespace

extern "C" {

BRIDGE_API FrameInfo GetLockedPixels(void) {
    FrameInfo result = {};
    std::shared_ptr<MappedShm> shm;
    {
        std::lock_guard lock(g_shm_mu);
        shm = g_current_shm;
    }
    if (!shm || !shm->mem.ctrl || !shm->mem.pixels_base) {
        return result;
    }

    auto *ctrl = shm->mem.ctrl;
    if (ctrl->active.load(std::memory_order_acquire) == 0) {
        return result;
    }

    const int64_t arrived = ctrl->frame_count.load(std::memory_order_acquire);
    const int64_t published = ctrl->published_frame.load(std::memory_order_acquire);
    if (arrived > 0 && published < arrived) {
        RequestLatestFrameConversion();
        std::lock_guard lock(g_shm_mu);
        shm = g_current_shm;
        if (!shm || !shm->mem.ctrl || !shm->mem.pixels_base) {
            return result;
        }
        ctrl = shm->mem.ctrl;
    }

    std::lock_guard pin_lock(shm->pin_mu);
    if (ctrl->active.load(std::memory_order_acquire) == 0) {
        return result;
    }

    int32_t idx = -1;
    if (shm->local_pin_refs > 0 && shm->local_pinned_slot >= 0) {
        // 并发 GetLockedPixels 复用已锁定槽位并递增引用计数，不覆写标量 pinned_slot
        idx = shm->local_pinned_slot;
        shm->local_pin_refs++;
    } else {
        for (int attempt = 0; attempt < 4; ++attempt) {
            const int32_t cand = ctrl->latest_slot.load(std::memory_order_acquire);
            if (cand < 0 || cand >= bridge_shm::kSlotCount) {
                return result;
            }
            // Dekker seq_cst 栅栏：锁定槽位后再确认 latest_slot 与会话活跃，防止写端并发覆写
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
        if (idx < 0) {
            return result;
        }
    }

    auto *token = new ActiveFrameLock{shm, idx};
    result.width = static_cast<uint32_t>(shm->width);
    result.height = static_cast<uint32_t>(shm->height);
    result.stride = static_cast<uint32_t>(shm->stride);
    result.length = static_cast<uint32_t>(
            static_cast<size_t>(shm->stride) * static_cast<size_t>(shm->height));
    result.data = shm->mem.pixels_base + static_cast<size_t>(idx) * shm->slot_size;
    result.frame_ref = token;
    return result;
}

BRIDGE_API int UnlockPixels(FrameInfo info) {
    if (!info.frame_ref) return 0;
    auto *token = reinterpret_cast<ActiveFrameLock *>(info.frame_ref);
    if (token->shm) {
        auto &shm = token->shm;
        std::lock_guard pin_lock(shm->pin_mu);
        if (shm->local_pin_refs > 0) {
            shm->local_pin_refs--;
            if (shm->local_pin_refs == 0) {
                int32_t expected = shm->local_pinned_slot;
                shm->local_pinned_slot = -1;
                if (shm->mem.ctrl && expected >= 0) {
                    shm->mem.ctrl->pinned_slot.compare_exchange_strong(
                            expected, -1, std::memory_order_release, std::memory_order_relaxed);
                }
            }
        }
    }
    delete token;
    return 0;
}

} // extern "C"

JNIEXPORT jint JNICALL JNI_OnLoad(JavaVM *vm, void *) {
    JNIEnv *env = nullptr;
    if (vm->GetEnv(reinterpret_cast<void **>(&env), JNI_VERSION_1_6) != JNI_OK || !env) {
        return JNI_ERR;
    }
    jclass cls = env->FindClass(kBridgeClientClass);
    if (!cls) {
        CheckJNIException(env, "FindClass(BridgeClientLib)");
        return JNI_ERR;
    }
    if (env->RegisterNatives(cls, gClientMethods,
                             static_cast<jint>(sizeof(gClientMethods) / sizeof(gClientMethods[0]))) < 0) {
        CheckJNIException(env, "RegisterNatives(BridgeClientLib)");
        env->DeleteLocalRef(cls);
        return JNI_ERR;
    }
    env->DeleteLocalRef(cls);

    if (!InitInputBridge(vm, env, kBridgeClientDriverClass)) {
        return JNI_ERR;
    }
    return JNI_VERSION_1_6;
}

JNIEXPORT void JNICALL JNI_OnUnload(JavaVM *vm, void *) {
    JNIEnv *env = nullptr;
    if (vm->GetEnv(reinterpret_cast<void **>(&env), JNI_VERSION_1_6) == JNI_OK && env) {
        ReleaseInputBridge(env);
    }
}
