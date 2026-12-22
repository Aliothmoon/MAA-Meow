#include "bridge_capture.h"

#include "bridge_frame_buffer.h"
#include "bridge_preview.h"

#include <android/native_window.h>
#include <android/native_window_jni.h>
#include <media/NdkImage.h>
#include <media/NdkImageReader.h>

#include <atomic>
#include <chrono>
#include <cstdio>
#include <mutex>
#include <thread>

struct NativeCapturer {
    AImageReader *reader = nullptr;
    ANativeWindow *window = nullptr;
    AImageReader_ImageListener listener{};
    std::atomic<bool> closing{false};
    std::atomic<int> callbacksInFlight{0};
    std::shared_ptr<std::atomic<int>> liveImages = std::make_shared<std::atomic<int>>(0);
    int width = 0;
    int height = 0;
    media_status_t lastAcquireError = AMEDIA_OK;
};

static NativeCapturer *g_capturer = nullptr;

// 顺序同 kReleaseStageNames
enum ReleaseStage : int {
    RELEASE_IDLE = 0,
    RELEASE_DETACH_LISTENER,
    RELEASE_WAIT_CALLBACK,
    RELEASE_DRAIN_PREVIEW,
    RELEASE_DELETE_READER,
    RELEASE_BLANK_PREVIEW,
    RELEASE_FRAME_BUFFERS,
};

static constexpr const char *kReleaseStageNames[] = {
        "idle", "detach_listener", "wait_callback", "drain_preview", "delete_reader", "blank_preview",
        "frame_buffers",
};

static std::atomic<int> g_release_stage{RELEASE_IDLE};
static std::atomic<int64_t> g_release_stage_since_ms{0};

// AImageReader_delete 持 reader 锁等回调线程退出，回调里 acquire 也要这把锁
// 关闭前须让进行中的回调放完，之后到来的回调不再碰 reader
static constexpr int64_t kLiveImageWaitTimeoutMs = 1000;
static std::atomic<bool> g_closing{false};
static std::atomic<int64_t> g_arrived_seq{0};
static std::mutex g_latest_mutex;
static ImagePtr g_latest_image;
static int64_t g_latest_frame_id = 0;

static int64_t NowMs() {
    using namespace std::chrono;
    return duration_cast<milliseconds>(steady_clock::now().time_since_epoch()).count();
}

static void EnterReleaseStage(ReleaseStage stage) {
    g_release_stage_since_ms.store(NowMs(), std::memory_order_relaxed);
    g_release_stage.store(stage, std::memory_order_release);
}

static void SetLatestImage(ImagePtr image, int64_t frameId) {
    ImagePtr stale;
    {
        std::lock_guard lock(g_latest_mutex);
        stale = std::move(g_latest_image);
        g_latest_image = std::move(image);
        g_latest_frame_id = frameId;
    }
}

static bool WaitUntilZero(const std::atomic<int> &counter, int64_t timeoutMs = -1) {
    const int64_t startMs = timeoutMs >= 0 ? NowMs() : 0;
    while (counter.load(std::memory_order_seq_cst) != 0) {
        if (timeoutMs >= 0 && (NowMs() - startMs) >= timeoutMs) {
            return false;
        }
        std::this_thread::sleep_for(std::chrono::milliseconds(1));
    }
    return true;
}

static void ConsumeLatestImage(NativeCapturer *capturer, AImageReader *reader) {
    AImage *rawImage = nullptr;
    const media_status_t status = AImageReader_acquireLatestImage(reader, &rawImage);
    if (status != AMEDIA_OK || !rawImage) {
        // 同一错误只记一次，防逐帧刷屏
        if (status != AMEDIA_IMGREADER_NO_BUFFER_AVAILABLE && status != capturer->lastAcquireError) {
            capturer->lastAcquireError = status;
            LOGW("AImageReader_acquireLatestImage failed: %d", status);
        }
        return;
    }
    auto live = capturer->liveImages;
    live->fetch_add(1, std::memory_order_acq_rel);
    ImagePtr image(rawImage, [live = std::move(live)](AImage *img) {
        if (img) AImage_delete(img);
        live->fetch_sub(1, std::memory_order_acq_rel);
    });

    const int64_t frameId = g_arrived_seq.fetch_add(1, std::memory_order_acq_rel) + 1;
    SetLatestImage(image, frameId);

    // 先暂存再公开帧号：消费端看到新 frame_count 时 g_latest_image 必然已就位
    PublishArrivedFrame(frameId);
    DispatchPreview(image);
}

bool EnsureLatestFrameConverted() {
    if (g_closing.load(std::memory_order_acquire)) {
        return false;
    }

    ImagePtr image;
    int64_t frameId = 0;
    {
        std::lock_guard lock(g_latest_mutex);
        image = g_latest_image;
        frameId = g_latest_frame_id;
    }
    if (!image || frameId <= 0) {
        return false;
    }

    AHardwareBuffer *hb = nullptr;
    if (AImage_getHardwareBuffer(image.get(), &hb) != AMEDIA_OK || !hb) {
        return false;
    }
    int32_t imageWidth = 0;
    int32_t imageHeight = 0;
    AImage_getWidth(image.get(), &imageWidth);
    AImage_getHeight(image.get(), &imageHeight);
    return WriteHardwareBufferToFrame(hb, frameId, imageWidth, imageHeight);
}

void DiscardPendingCaptureFrame(int64_t expectedFrameCount) {
    ImagePtr stale;
    {
        std::lock_guard lock(g_latest_mutex);
        if (g_latest_frame_id <= expectedFrameCount) {
            stale = std::move(g_latest_image);
            g_latest_frame_id = 0;
        }
    }
}

static void onImageAvailable(void *context, AImageReader *reader) {
    auto *capturer = static_cast<NativeCapturer *>(context);
    if (!capturer) {
        return;
    }
    // 先登记再判关闭；超时泄漏的旧实例永久保持 closing=true
    capturer->callbacksInFlight.fetch_add(1);
    if (!capturer->closing.load()) {
        ConsumeLatestImage(capturer, reader);
    }
    capturer->callbacksInFlight.fetch_sub(1);
}

jobject SetupNativeCapturer(JNIEnv *env, int width, int height) {
    ReleaseNativeCapturer();
    InitFrameBuffers(width, height);

    g_capturer = new NativeCapturer();
    g_capturer->width = width;
    g_capturer->height = height;

    g_arrived_seq.store(0, std::memory_order_release);
    media_status_t status = AImageReader_newWithUsage(
            width, height, AIMAGE_FORMAT_RGBA_8888,
            AHARDWAREBUFFER_USAGE_CPU_READ_OFTEN | AHARDWAREBUFFER_USAGE_GPU_SAMPLED_IMAGE, 6,
            &g_capturer->reader);
    if (status != AMEDIA_OK) {
        LOGE("AImageReader_newWithUsage failed: %d", status);
        delete g_capturer;
        g_capturer = nullptr;
        ReleaseFrameBuffers();
        return nullptr;
    }

    g_closing.store(false);
    g_capturer->listener.context = g_capturer;
    g_capturer->listener.onImageAvailable = onImageAvailable;
    status = AImageReader_setImageListener(g_capturer->reader, &g_capturer->listener);
    if (status != AMEDIA_OK) {
        LOGE("SetupNativeCapturer: AImageReader_setImageListener failed: %d", status);
        AImageReader_delete(g_capturer->reader);
        delete g_capturer;
        g_capturer = nullptr;
        ReleaseFrameBuffers();
        return nullptr;
    }

    status = AImageReader_getWindow(g_capturer->reader, &g_capturer->window);
    if (status != AMEDIA_OK || !g_capturer->window) {
        LOGE("SetupNativeCapturer: AImageReader_getWindow failed: status=%d, window=%p",
             status, g_capturer->window);
        AImageReader_setImageListener(g_capturer->reader, nullptr);
        AImageReader_delete(g_capturer->reader);
        delete g_capturer;
        g_capturer = nullptr;
        ReleaseFrameBuffers();
        return nullptr;
    }

    return ANativeWindow_toSurface(env, g_capturer->window);
}

void ReleaseNativeCapturer() {
    if (g_capturer && g_capturer->reader) {
        g_closing.store(true, std::memory_order_release);
        g_capturer->closing.store(true);
        EnterReleaseStage(RELEASE_DETACH_LISTENER);
        AImageReader_setImageListener(g_capturer->reader, nullptr);
        EnterReleaseStage(RELEASE_WAIT_CALLBACK);
        WaitUntilZero(g_capturer->callbacksInFlight);
    }

    SetLatestImage(nullptr, 0);

    // 超时连同 capturer 一起泄漏，避免旧 looper 滞后回调 UAF 或串帧
    EnterReleaseStage(RELEASE_DRAIN_PREVIEW);
    DrainPreviewQueue();

    bool imagesDrained = true;
    if (g_capturer && g_capturer->liveImages) {
        imagesDrained = WaitUntilZero(*g_capturer->liveImages, kLiveImageWaitTimeoutMs);
        if (!imagesDrained) {
            LOGW("ReleaseNativeCapturer: %d AImage(s) still live after %lldms, leaking reader/capturer",
                 g_capturer->liveImages->load(std::memory_order_acquire),
                 static_cast<long long>(kLiveImageWaitTimeoutMs));
        }
    }

    if (g_capturer) {
        if (imagesDrained) {
            if (g_capturer->reader) {
                EnterReleaseStage(RELEASE_DELETE_READER);
                AImageReader_delete(g_capturer->reader);
            }
            delete g_capturer;
        }
        g_capturer = nullptr;
        LOGI("NativeCapturer released");
    }

    // 那块屏没了，预览上留着的是它的最后一帧；listener 已摘，帧计数不会再变
    EnterReleaseStage(RELEASE_BLANK_PREVIEW);
    BlankPreview(GetFrameCount());
    EnterReleaseStage(RELEASE_FRAME_BUFFERS);
    ReleaseFrameBuffers();
    EnterReleaseStage(RELEASE_IDLE);
}

std::string DescribeReleaseStage() {
    const int stage = g_release_stage.load(std::memory_order_acquire);
    // InitFrameBuffers 也会单独调 ReleaseFrameBuffers，不经收尾阶段
    const std::string buffers = DescribeFrameBufferRelease();
    if (stage == RELEASE_IDLE) {
        return buffers.empty() ? std::string() : "frame_buffers " + buffers;
    }
    char buf[96];
    snprintf(buf, sizeof(buf), "%s for %lldms", kReleaseStageNames[stage],
             static_cast<long long>(NowMs() - g_release_stage_since_ms.load(std::memory_order_relaxed)));
    std::string out(buf);
    if (!buffers.empty()) {
        out += " ";
        out += buffers;
    }
    return out;
}
