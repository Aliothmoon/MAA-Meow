#include "bridge_frame_buffer.h"
#include "bridge_shm.h"

#include <android/bitmap.h>
#include <android/sharedmem.h>

#include <atomic>
#include <chrono>
#include <climits>
#include <cstdio>
#include <cstdlib>
#include <cstring>
#include <fcntl.h>
#include <mutex>
#include <sys/mman.h>
#include <thread>
#include <unistd.h>

#if defined(__ARM_NEON)
#include <arm_neon.h>
#endif

namespace {

struct ShmSession {
    int epoch = 0;
    int width = 0;
    int height = 0;
    int stride = 0;
    size_t slot_size = 0;
    bool client_allocated = false;
    bridge_shm::ShmMappedBuffers mem{};
};

// 锁顺序恒定：g_lifecycle_mutex -> g_write_mutex -> g_ctrl_ptr_mutex
std::mutex g_lifecycle_mutex;
std::mutex g_write_mutex;
std::mutex g_ctrl_ptr_mutex;
ShmSession g_shm{};
std::atomic<bridge_shm::BridgeCtrlPage *> g_active_ctrl{nullptr};
std::atomic<int> g_epoch_counter{0};
std::atomic<bool> g_frame_buffers_initialized{false};
std::atomic<int> g_local_reader_counts[bridge_shm::kSlotCount] = {0, 0, 0};
std::atomic<int> g_release_slot{-1};
std::atomic<int64_t> g_last_frame_count{0};

// JNI 通知句柄（用于 SHM 建好/销毁时主动推送给 RemoteServiceImpl -> :maacore）
JavaVM *g_jvm = nullptr;
jclass g_bridge_cls = nullptr;
jmethodID g_alloc_shm_client = nullptr;
jmethodID g_on_shm_changed = nullptr;
jmethodID g_on_shm_detached = nullptr;

uint64_t GetSessionNonce() {
    static const uint64_t nonce = []() {
        uint64_t v = 0;
        arc4random_buf(&v, sizeof(v));
        return v != 0 ? v : 1u;
    }();
    return nonce;
}

bool TryAllocateShmViaClient(size_t pixels_bytes, size_t ctrl_bytes, int *out_px_fd, int *out_ct_fd) {
    if (!g_jvm || !g_bridge_cls || !g_alloc_shm_client) return false;
    ScopedJniEnv jni(g_jvm);
    if (!jni.env) return false;
    bool ok = false;
    auto arr = static_cast<jintArray>(jni.env->CallStaticObjectMethod(
            g_bridge_cls, g_alloc_shm_client,
            static_cast<jlong>(pixels_bytes), static_cast<jint>(ctrl_bytes)));
    if (!CheckJNIException(jni.env, "NativeBridgeLib.allocateShmFromClient") && arr) {
        if (jni.env->GetArrayLength(arr) == 2) {
            jint vals[2] = {-1, -1};
            jni.env->GetIntArrayRegion(arr, 0, 2, vals);
            if (vals[0] >= 0 && vals[1] >= 0) {
                *out_px_fd = vals[0];
                *out_ct_fd = vals[1];
                ok = true;
            } else {
                if (vals[0] >= 0) close(vals[0]);
                if (vals[1] >= 0) close(vals[1]);
            }
        }
        jni.env->DeleteLocalRef(arr);
    }
    return ok;
}

class ScopedAppTmpfsFsCreate {
public:
    ScopedAppTmpfsFsCreate() {
        fd_ = open("/proc/thread-self/attr/fscreate", O_WRONLY | O_CLOEXEC);
        if (fd_ >= 0) {
            constexpr char kCtx[] = "u:object_r:appdomain_tmpfs:s0";
            ssize_t n = write(fd_, kCtx, sizeof(kCtx));
            (void) n;
        }
    }
    ~ScopedAppTmpfsFsCreate() {
        if (fd_ >= 0) {
            ssize_t n = write(fd_, nullptr, 0);
            (void) n;
            close(fd_);
        }
    }
private:
    int fd_ = -1;
};

void ProcessFrameDataV2(
        const uint8_t *__restrict src,
        uint8_t *__restrict dst_bgr,
        int width,
        int height,
        size_t src_stride) {
    for (int y = 0; y < height; ++y) {
        const uint8_t *s = src + static_cast<size_t>(y) * src_stride;
        uint8_t *d3 = dst_bgr + static_cast<size_t>(y) * width * 3;
        int x = 0;

#if defined(__ARM_NEON)
        for (; x <= width - 16; x += 16) {
            uint8x16x4_t rgba = vld4q_u8(s);
            s += 64;
            uint8x16x3_t bgr;
            bgr.val[0] = rgba.val[2];
            bgr.val[1] = rgba.val[1];
            bgr.val[2] = rgba.val[0];
            vst3q_u8(d3, bgr);
            d3 += 48;
        }
        for (; x <= width - 8; x += 8) {
            uint8x8x4_t rgba = vld4_u8(s);
            s += 32;
            uint8x8x3_t bgr;
            bgr.val[0] = rgba.val[2];
            bgr.val[1] = rgba.val[1];
            bgr.val[2] = rgba.val[0];
            vst3_u8(d3, bgr);
            d3 += 24;
        }
#endif
        for (; x < width; ++x) {
            d3[0] = s[2];
            d3[1] = s[1];
            d3[2] = s[0];
            s += 4;
            d3 += 3;
        }
    }
}

void NotifyShmChanged(int pixels_fd, int ctrl_fd) {
    if (!g_jvm || !g_bridge_cls || !g_on_shm_changed) return;
    ScopedJniEnv jni(g_jvm);
    if (!jni.env) return;
    int pfd = fcntl(pixels_fd, F_DUPFD_CLOEXEC, 0);
    int cfd = fcntl(ctrl_fd, F_DUPFD_CLOEXEC, 0);
    if (pfd >= 0 && cfd >= 0) {
        jni.env->CallStaticVoidMethod(g_bridge_cls, g_on_shm_changed, pfd, cfd);
        CheckJNIException(jni.env, "NativeBridgeLib.onShmChanged");
    } else {
        if (pfd >= 0) close(pfd);
        if (cfd >= 0) close(cfd);
    }
}

void NotifyShmDetached(int epoch) {
    if (!g_jvm || !g_bridge_cls || !g_on_shm_detached) return;
    ScopedJniEnv jni(g_jvm);
    if (!jni.env) return;
    jni.env->CallStaticVoidMethod(g_bridge_cls, g_on_shm_detached, epoch);
    CheckJNIException(jni.env, "NativeBridgeLib.onShmDetached");
}

int PickFreeWriteSlotLocked() {
    auto *ctrl = g_shm.mem.ctrl;
    if (!ctrl || !g_frame_buffers_initialized.load(std::memory_order_acquire)) {
        return -1;
    }
    const int32_t latest = ctrl->latest_slot.load(std::memory_order_seq_cst);
    const int32_t pinned = ctrl->pinned_slot.load(std::memory_order_seq_cst);
    for (int i = 0; i < bridge_shm::kSlotCount; ++i) {
        if (i == latest || i == pinned) continue;
        if (g_local_reader_counts[i].load(std::memory_order_acquire) > 0) continue;
        return i;
    }
    return -1;
}

int AcquireWriteSlotPatientlyLocked() {
    constexpr int kAttempts = 20;
    for (int a = 0; a < kAttempts; ++a) {
        int slot = PickFreeWriteSlotLocked();
        if (slot >= 0) return slot;
        if (!g_frame_buffers_initialized.load(std::memory_order_acquire)) return -1;
        std::this_thread::sleep_for(std::chrono::microseconds(500));
    }
    return -1;
}

void DestroyShmResourcesLocked() {
    g_shm.mem.UnmapAndClose();
    g_shm = ShmSession{};
}

jobject BuildArgb8888BitmapFromBgr(JNIEnv *env, const uint8_t *bgr, int width, int height) {
    jclass bitmapClass = env->FindClass("android/graphics/Bitmap");
    jclass configClass = env->FindClass("android/graphics/Bitmap$Config");
    if (!bitmapClass || !configClass) {
        env->ExceptionClear();
        return nullptr;
    }

    jfieldID argb8888Field = env->GetStaticFieldID(
            configClass, "ARGB_8888", "Landroid/graphics/Bitmap$Config;");
    jmethodID createBitmapMethod = env->GetStaticMethodID(
            bitmapClass, "createBitmap",
            "(IILandroid/graphics/Bitmap$Config;)Landroid/graphics/Bitmap;");
    if (!argb8888Field || !createBitmapMethod) {
        env->ExceptionClear();
        return nullptr;
    }

    jobject argb8888Config = env->GetStaticObjectField(configClass, argb8888Field);
    if (!argb8888Config) {
        env->ExceptionClear();
        return nullptr;
    }

    jobject bitmap = env->CallStaticObjectMethod(bitmapClass, createBitmapMethod, width, height,
                                                 argb8888Config);
    if (env->ExceptionCheck() || !bitmap) {
        env->ExceptionClear();
        return nullptr;
    }

    void *pixels = nullptr;
    if (AndroidBitmap_lockPixels(env, bitmap, &pixels) != ANDROID_BITMAP_RESULT_SUCCESS || !pixels) {
        return nullptr;
    }

    AndroidBitmapInfo info;
    if (AndroidBitmap_getInfo(env, bitmap, &info) != ANDROID_BITMAP_RESULT_SUCCESS) {
        AndroidBitmap_unlockPixels(env, bitmap);
        return nullptr;
    }

    auto *dst = static_cast<uint8_t *>(pixels);
    const uint8_t *src = bgr;
    const size_t srcRowBytes = static_cast<size_t>(width) * 3;
    for (int y = 0; y < height; ++y) {
        const uint8_t *s = src + static_cast<size_t>(y) * srcRowBytes;
        uint8_t *d = dst + static_cast<size_t>(y) * info.stride;
        for (int x = 0; x < width; ++x) {
            d[0] = s[2];
            d[1] = s[1];
            d[2] = s[0];
            d[3] = 255;
            s += 3;
            d += 4;
        }
    }

    AndroidBitmap_unlockPixels(env, bitmap);
    return bitmap;
}

} // namespace

void InitShmNotifier(JavaVM *vm, JNIEnv *env, jclass nativeBridgeClass) {
    g_jvm = vm;
    g_bridge_cls = static_cast<jclass>(env->NewGlobalRef(nativeBridgeClass));
    g_alloc_shm_client = env->GetStaticMethodID(nativeBridgeClass, "allocateShmFromClient", "(JI)[I");
    g_on_shm_changed = env->GetStaticMethodID(nativeBridgeClass, "onShmChanged", "(II)V");
    g_on_shm_detached = env->GetStaticMethodID(nativeBridgeClass, "onShmDetached", "(I)V");
    if (CheckJNIException(env, "InitShmNotifier")) {
        g_alloc_shm_client = nullptr;
        g_on_shm_changed = nullptr;
        g_on_shm_detached = nullptr;
    }
}

void ReleaseShmNotifier(JNIEnv *env) {
    std::lock_guard lifecycle_lock(g_lifecycle_mutex);
    g_alloc_shm_client = nullptr;
    g_on_shm_changed = nullptr;
    g_on_shm_detached = nullptr;
    if (g_bridge_cls && env) {
        env->DeleteGlobalRef(g_bridge_cls);
    }
    g_bridge_cls = nullptr;
    g_jvm = nullptr;
}

void ClearRemotePinnedSlot() {
    std::lock_guard lock(g_ctrl_ptr_mutex);
    if (auto *ctrl = g_active_ctrl.load(std::memory_order_acquire)) {
        ctrl->pinned_slot.store(-1, std::memory_order_seq_cst);
    }
}

void PushCurrentShm() {
    int pfd = -1;
    int cfd = -1;
    {
        std::lock_guard lock(g_write_mutex);
        if (!g_frame_buffers_initialized.load(std::memory_order_acquire) ||
            g_shm.mem.pixels_fd < 0 || g_shm.mem.ctrl_fd < 0) {
            return;
        }
        pfd = fcntl(g_shm.mem.pixels_fd, F_DUPFD_CLOEXEC, 0);
        cfd = fcntl(g_shm.mem.ctrl_fd, F_DUPFD_CLOEXEC, 0);
    }
    if (pfd >= 0 && cfd >= 0) {
        NotifyShmChanged(pfd, cfd);
    }
    if (pfd >= 0) close(pfd);
    if (cfd >= 0) close(cfd);
}

namespace {

void ReleaseFrameBuffersLifecycleLocked() {
    int detachedEpoch = -1;
    {
        std::lock_guard lock(g_write_mutex);
        if (!g_frame_buffers_initialized.load(std::memory_order_acquire) && g_shm.mem.pixels_fd < 0) {
            return;
        }
        g_frame_buffers_initialized.store(false, std::memory_order_release);
        detachedEpoch = g_shm.epoch;
        if (g_shm.mem.ctrl) {
            g_shm.mem.ctrl->active.store(0, std::memory_order_release);
        }

        // 等本进程局部读结束（如截图编码）；远端 :maacore 持有独立只读 fd 与映射，无需睡眠等待 pinned_slot
        for (int i = 0; i < bridge_shm::kSlotCount; ++i) {
            g_release_slot.store(i, std::memory_order_release);
            while (g_local_reader_counts[i].load(std::memory_order_acquire) > 0) {
                std::this_thread::yield();
            }
        }

        // munmap 前清空 g_active_ctrl，确保 ClearRemotePinnedSlot 不会访问已解除映射的控制页
        {
            std::lock_guard ctrl_lock(g_ctrl_ptr_mutex);
            g_active_ctrl.store(nullptr, std::memory_order_release);
        }

        g_release_slot.store(-1, std::memory_order_release);
        DestroyShmResourcesLocked();
        g_last_frame_count.store(0, std::memory_order_release);
    }

    if (detachedEpoch > 0) {
        NotifyShmDetached(detachedEpoch);
    }
}

} // namespace

void InitFrameBuffers(int width, int height) {
    if (width <= 0 || height <= 0 || width > INT_MAX / 3) {
        LOGE("InitFrameBuffers: invalid dimensions %dx%d", width, height);
        return;
    }
    const size_t stride = static_cast<size_t>(width) * 3u;
    const size_t heightSz = static_cast<size_t>(height);
    if (heightSz > SIZE_MAX / stride) {
        LOGE("InitFrameBuffers: rawBgr overflow %dx%d", width, height);
        return;
    }
    const size_t rawBgr = stride * heightSz;
    if (rawBgr > static_cast<size_t>(INT_MAX) - 63u) {
        LOGE("InitFrameBuffers: slotSize overflow %dx%d raw=%zu", width, height, rawBgr);
        return;
    }
    const size_t slotSize = bridge_shm::AlignSlotSize64(rawBgr);
    if (slotSize > SIZE_MAX / bridge_shm::kSlotCount) {
        LOGE("InitFrameBuffers: pixelsTotal overflow slot=%zu", slotSize);
        return;
    }
    const size_t pixelsTotal = slotSize * bridge_shm::kSlotCount;

    std::lock_guard lifecycle_lock(g_lifecycle_mutex);
    ReleaseFrameBuffersLifecycleLocked();

    int pixelsFd = -1;
    int ctrlFd = -1;
    const bool clientAllocated = TryAllocateShmViaClient(
            pixelsTotal, bridge_shm::kCtrlPageSize, &pixelsFd, &ctrlFd);
    if (!clientAllocated) {
        ScopedAppTmpfsFsCreate fscreate_guard;
        pixelsFd = ASharedMemory_create("maameow_fb_px", pixelsTotal);
        if (pixelsFd < 0) {
            LOGE("InitFrameBuffers: ASharedMemory_create(pixels, %zu) failed errno=%d", pixelsTotal, errno);
            return;
        }
        ctrlFd = ASharedMemory_create("maameow_fb_ctrl", bridge_shm::kCtrlPageSize);
        if (ctrlFd < 0) {
            LOGE("InitFrameBuffers: ASharedMemory_create(ctrl) failed errno=%d", errno);
            close(pixelsFd);
            return;
        }
    }

    bridge_shm::ShmMappedBuffers mapped{};
    if (!bridge_shm::MapShmPair(pixelsFd, pixelsTotal, true, ctrlFd, &mapped)) {
        LOGE("InitFrameBuffers: MapShmPair failed errno=%d", errno);
        return;
    }

    const int epoch = g_epoch_counter.fetch_add(1, std::memory_order_acq_rel) + 1;
    auto *ctrl = mapped.ctrl;
    bridge_shm::InitCtrlHeader(
            ctrl,
            static_cast<uint32_t>(epoch),
            static_cast<uint32_t>(width),
            static_cast<uint32_t>(height),
            static_cast<uint32_t>(stride),
            static_cast<uint32_t>(slotSize),
            GetSessionNonce());
    for (int i = 0; i < bridge_shm::kSlotCount; ++i) {
        g_local_reader_counts[i].store(0, std::memory_order_relaxed);
    }
    ctrl->active.store(1, std::memory_order_release);

    int notifyPixelsFd = -1;
    int notifyCtrlFd = -1;
    {
        std::lock_guard lock(g_write_mutex);
        g_shm.epoch = epoch;
        g_shm.width = width;
        g_shm.height = height;
        g_shm.stride = static_cast<int>(stride);
        g_shm.slot_size = slotSize;
        g_shm.client_allocated = clientAllocated;
        g_shm.mem = mapped;
        {
            std::lock_guard ctrl_lock(g_ctrl_ptr_mutex);
            g_active_ctrl.store(ctrl, std::memory_order_release);
        }
        g_last_frame_count.store(0, std::memory_order_release);
        g_frame_buffers_initialized.store(true, std::memory_order_release);

        // 持锁期间立刻 dup 独立 fd 供通知使用，避免释放锁后与销毁竞态
        notifyPixelsFd = fcntl(mapped.pixels_fd, F_DUPFD_CLOEXEC, 0);
        notifyCtrlFd = fcntl(mapped.ctrl_fd, F_DUPFD_CLOEXEC, 0);
    }

    LOGI("InitFrameBuffers: SHM ready epoch=%d %dx%d slot=%zu total=%zu",
         epoch, width, height, slotSize, pixelsTotal);
    if (notifyPixelsFd >= 0 && notifyCtrlFd >= 0) {
        NotifyShmChanged(notifyPixelsFd, notifyCtrlFd);
    } else {
        LOGE("InitFrameBuffers: dup notify fds failed");
    }
    if (notifyPixelsFd >= 0) close(notifyPixelsFd);
    if (notifyCtrlFd >= 0) close(notifyCtrlFd);
}

bool EnsureClientAllocatedShm() {
    std::lock_guard lifecycle_lock(g_lifecycle_mutex);
    int width = 0;
    int height = 0;
    int stride = 0;
    size_t slotSize = 0;
    size_t pixelsTotal = 0;
    {
        std::lock_guard lock(g_write_mutex);
        if (!g_frame_buffers_initialized.load(std::memory_order_acquire) ||
            !g_shm.mem.ctrl || g_shm.client_allocated) {
            return false;
        }
        width = g_shm.width;
        height = g_shm.height;
        stride = g_shm.stride;
        slotSize = g_shm.slot_size;
        pixelsTotal = g_shm.mem.pixels_total_size;
    }

    int pixelsFd = -1;
    int ctrlFd = -1;
    if (!TryAllocateShmViaClient(pixelsTotal, bridge_shm::kCtrlPageSize, &pixelsFd, &ctrlFd)) {
        return false;
    }

    bridge_shm::ShmMappedBuffers nextMem{};
    if (!bridge_shm::MapShmPair(pixelsFd, pixelsTotal, true, ctrlFd, &nextMem)) {
        LOGE("EnsureClientAllocatedShm: MapShmPair failed errno=%d", errno);
        return false;
    }

    const int epoch = g_epoch_counter.fetch_add(1, std::memory_order_acq_rel) + 1;
    auto *newCtrl = nextMem.ctrl;
    bridge_shm::InitCtrlHeader(
            newCtrl,
            static_cast<uint32_t>(epoch),
            static_cast<uint32_t>(width),
            static_cast<uint32_t>(height),
            static_cast<uint32_t>(stride),
            static_cast<uint32_t>(slotSize),
            GetSessionNonce());

    int detachedEpoch = -1;
    int notifyPixelsFd = -1;
    int notifyCtrlFd = -1;
    {
        std::lock_guard lock(g_write_mutex);
        if (!g_frame_buffers_initialized.load(std::memory_order_acquire) ||
            !g_shm.mem.ctrl || g_shm.client_allocated ||
            g_shm.mem.pixels_total_size != pixelsTotal) {
            nextMem.UnmapAndClose();
            return false;
        }

        // 迁移已落盘的最新一帧到新共享内存槽 0，避免切换后丢首帧
        const int32_t oldSlot = g_shm.mem.ctrl->latest_slot.load(std::memory_order_acquire);
        const int64_t oldPublished = g_shm.mem.ctrl->published_frame.load(std::memory_order_acquire);
        const int64_t oldSlotFrame = (oldSlot >= 0 && oldSlot < bridge_shm::kSlotCount)
                                     ? g_shm.mem.ctrl->slot_frame[oldSlot].load(std::memory_order_acquire)
                                     : 0;
        if (oldSlotFrame != 0 && g_shm.mem.pixels_base) {
            std::memcpy(nextMem.pixels_base,
                        g_shm.mem.pixels_base + static_cast<size_t>(oldSlot) * slotSize,
                        slotSize);
            // 黑帧沿用 kBlankFrameCount，BlankFrame 的去重判断才不失效
            newCtrl->slot_frame[0].store(oldSlotFrame, std::memory_order_relaxed);
            newCtrl->latest_slot.store(0, std::memory_order_relaxed);
            newCtrl->published_frame.store(oldPublished, std::memory_order_relaxed);
        }
        newCtrl->active.store(1, std::memory_order_release);

        detachedEpoch = g_shm.epoch;
        g_shm.mem.ctrl->active.store(0, std::memory_order_release);
        for (int i = 0; i < bridge_shm::kSlotCount; ++i) {
            g_release_slot.store(i, std::memory_order_release);
            while (g_local_reader_counts[i].load(std::memory_order_acquire) > 0) {
                std::this_thread::yield();
            }
        }
        {
            std::lock_guard ctrl_lock(g_ctrl_ptr_mutex);
            const int64_t latestCount = g_shm.mem.ctrl->frame_count.load(std::memory_order_acquire);
            newCtrl->frame_count.store(latestCount, std::memory_order_release);
            g_active_ctrl.store(newCtrl, std::memory_order_release);
        }
        g_release_slot.store(-1, std::memory_order_release);
        DestroyShmResourcesLocked();

        g_shm.epoch = epoch;
        g_shm.width = width;
        g_shm.height = height;
        g_shm.stride = stride;
        g_shm.slot_size = slotSize;
        g_shm.client_allocated = true;
        g_shm.mem = nextMem;
        g_frame_buffers_initialized.store(true, std::memory_order_release);

        notifyPixelsFd = fcntl(nextMem.pixels_fd, F_DUPFD_CLOEXEC, 0);
        notifyCtrlFd = fcntl(nextMem.ctrl_fd, F_DUPFD_CLOEXEC, 0);
    }

    LOGI("EnsureClientAllocatedShm: upgraded fallback SHM oldEpoch=%d -> newEpoch=%d (%dx%d)",
         detachedEpoch, epoch, width, height);
    if (notifyPixelsFd >= 0 && notifyCtrlFd >= 0) {
        NotifyShmChanged(notifyPixelsFd, notifyCtrlFd);
    }
    if (notifyPixelsFd >= 0) close(notifyPixelsFd);
    if (notifyCtrlFd >= 0) close(notifyCtrlFd);
    return true;
}

void ReleaseFrameBuffers() {
    std::lock_guard lifecycle_lock(g_lifecycle_mutex);
    ReleaseFrameBuffersLifecycleLocked();
}

std::string DescribeFrameBufferRelease() {
    const int slot = g_release_slot.load(std::memory_order_acquire);
    if (slot < 0 || slot >= bridge_shm::kSlotCount) {
        return {};
    }
    char buf[96];
    snprintf(buf, sizeof(buf), "slot=%d local_readers=%d", slot,
             g_local_reader_counts[slot].load(std::memory_order_acquire));
    return buf;
}

void PublishArrivedFrame(int64_t frameId) {
    if (frameId <= 0) {
        return;
    }
    std::lock_guard ctrl_lock(g_ctrl_ptr_mutex);
    if (auto *ctrl = g_active_ctrl.load(std::memory_order_acquire)) {
        ctrl->frame_count.store(frameId, std::memory_order_release);
        g_last_frame_count.store(frameId, std::memory_order_release);
    }
}

bool WriteHardwareBufferToFrame(AHardwareBuffer *buffer, int64_t frameId) {
    if (!buffer || frameId <= 0 || !g_frame_buffers_initialized.load(std::memory_order_acquire)) {
        return false;
    }

    std::lock_guard lock(g_write_mutex);
    if (!g_frame_buffers_initialized.load(std::memory_order_acquire) ||
        !g_shm.mem.ctrl || !g_shm.mem.pixels_base) {
        return false;
    }
    if (g_shm.mem.ctrl->published_frame.load(std::memory_order_acquire) >= frameId) {
        return true;
    }
    AHardwareBuffer_Desc desc{};
    AHardwareBuffer_describe(buffer, &desc);
    if (desc.width < static_cast<uint32_t>(g_shm.width) ||
        desc.height < static_cast<uint32_t>(g_shm.height) ||
        desc.stride < desc.width ||
        desc.stride > static_cast<uint32_t>(SIZE_MAX / 4u)) {
        LOGW("WriteHardwareBufferToFrame: buffer desc mismatch %ux%u stride=%u vs shm %dx%d",
             desc.width, desc.height, desc.stride, g_shm.width, g_shm.height);
        return false;
    }

    const int slot = AcquireWriteSlotPatientlyLocked();
    if (slot < 0) {
        return false;
    }

    void *srcAddr = nullptr;
    if (AHardwareBuffer_lock(buffer, AHARDWAREBUFFER_USAGE_CPU_READ_OFTEN, -1, nullptr, &srcAddr) != 0) {
        return false;
    }
    if (!srcAddr) {
        AHardwareBuffer_unlock(buffer, nullptr);
        return false;
    }
    uint8_t *dst = g_shm.mem.pixels_base + static_cast<size_t>(slot) * g_shm.slot_size;
    ProcessFrameDataV2(static_cast<uint8_t *>(srcAddr), dst, g_shm.width, g_shm.height,
                       static_cast<size_t>(desc.stride) * 4u);
    AHardwareBuffer_unlock(buffer, nullptr);

    g_shm.mem.ctrl->slot_frame[slot].store(frameId, std::memory_order_release);
    g_shm.mem.ctrl->latest_slot.store(slot, std::memory_order_seq_cst);
    g_shm.mem.ctrl->published_frame.store(frameId, std::memory_order_release);
    return true;
}

int64_t GetFrameCount() {
    return g_last_frame_count.load(std::memory_order_acquire);
}

bool BlankFrame(int64_t expectedFrameCount) {
    if (expectedFrameCount <= 0 || !g_frame_buffers_initialized.load(std::memory_order_acquire)) {
        return false;
    }

    std::lock_guard lock(g_write_mutex);
    if (!g_frame_buffers_initialized.load(std::memory_order_acquire) ||
        !g_shm.mem.ctrl || !g_shm.mem.pixels_base) {
        return false;
    }
    if (g_shm.mem.ctrl->frame_count.load(std::memory_order_acquire) != expectedFrameCount ||
        g_shm.mem.ctrl->published_frame.load(std::memory_order_acquire) > expectedFrameCount) {
        return false;
    }
    const int32_t cur = g_shm.mem.ctrl->latest_slot.load(std::memory_order_acquire);
    if (cur >= 0 && cur < bridge_shm::kSlotCount &&
        g_shm.mem.ctrl->slot_frame[cur].load(std::memory_order_acquire) == bridge_shm::kBlankFrameCount &&
        g_shm.mem.ctrl->published_frame.load(std::memory_order_acquire) >= expectedFrameCount) {
        return false;
    }

    const int slot = AcquireWriteSlotPatientlyLocked();
    if (slot < 0) {
        return false;
    }
    uint8_t *dst = g_shm.mem.pixels_base + static_cast<size_t>(slot) * g_shm.slot_size;
    std::memset(dst, 0, static_cast<size_t>(g_shm.width) * g_shm.height * 3);
    g_shm.mem.ctrl->slot_frame[slot].store(bridge_shm::kBlankFrameCount, std::memory_order_release);
    g_shm.mem.ctrl->latest_slot.store(slot, std::memory_order_seq_cst);
    g_shm.mem.ctrl->published_frame.store(expectedFrameCount, std::memory_order_release);
    return true;
}

jobject CreateFrameBufferBitmap(JNIEnv *env) {
    int slot = -1;
    int width = 0;
    int height = 0;
    const uint8_t *bgr = nullptr;
    {
        std::lock_guard lock(g_write_mutex);
        if (!g_frame_buffers_initialized.load(std::memory_order_acquire) ||
            !g_shm.mem.ctrl || !g_shm.mem.pixels_base) {
            return nullptr;
        }
        slot = g_shm.mem.ctrl->latest_slot.load(std::memory_order_acquire);
        if (slot < 0 || slot >= bridge_shm::kSlotCount ||
            g_shm.mem.ctrl->slot_frame[slot].load(std::memory_order_acquire) == 0) {
            return nullptr;
        }
        g_local_reader_counts[slot].fetch_add(1, std::memory_order_acquire);
        width = g_shm.width;
        height = g_shm.height;
        bgr = g_shm.mem.pixels_base + static_cast<size_t>(slot) * g_shm.slot_size;
    }

    jobject bitmap = BuildArgb8888BitmapFromBgr(env, bgr, width, height);
    g_local_reader_counts[slot].fetch_sub(1, std::memory_order_release);
    return bitmap;
}
