#include "bridge_capture.h"
#include "bridge_frame_buffer.h"
#include "bridge_internal.h"
#include "bridge_preview.h"
#include "worker_host_jni.h"

static jstring ping(JNIEnv *env, jclass clazz) {
    (void) clazz;
    return env->NewStringUTF("LibBridge");
}

static jobject nativeGetFrameBufferBitmap(JNIEnv *env, jclass clazz) {
    (void) clazz;
    EnsureLatestFrameConverted();
    return CreateFrameBufferBitmap(env);
}

static void nativeSetPreviewSurface(JNIEnv *env, jclass clazz, jobject jSurface) {
    (void) clazz;
    SetPreviewSurface(env, jSurface);
}

static void nativeSetPreviewMinIntervalMs(JNIEnv *env, jclass clazz, jint intervalMs) {
    (void) env;
    (void) clazz;
    SetPreviewMinIntervalMs(static_cast<int>(intervalMs));
}

static void nativeShutdownPreview(JNIEnv *env, jclass clazz) {
    (void) clazz;
    ShutdownPreview(env);
}

static jobject nativeSetupNativeCapturer(JNIEnv *env, jclass clazz, jint width, jint height) {
    (void) clazz;
    return SetupNativeCapturer(env, width, height);
}

static void nativeReleaseNativeCapturer(JNIEnv *env, jclass clazz) {
    (void) env;
    (void) clazz;
    ReleaseNativeCapturer();
}

static jlong nativeGetFrameCount(JNIEnv *env, jclass clazz) {
    (void) env;
    (void) clazz;
    return static_cast<jlong>(GetFrameCount());
}

static jboolean nativeBlankFrame(JNIEnv *env, jclass clazz, jlong expectedFrameCount) {
    (void) env;
    (void) clazz;
    const auto expected = static_cast<int64_t>(expectedFrameCount);
    if (!BlankFrame(expected)) {
        return JNI_FALSE;
    }
    DiscardPendingCaptureFrame(expected);
    BlankPreview(expected);
    return JNI_TRUE;
}

static jstring nativeDescribeReleaseStage(JNIEnv *env, jclass clazz) {
    (void) clazz;
    return env->NewStringUTF(DescribeReleaseStage().c_str());
}

static void nativeClearRemotePinnedSlot(JNIEnv *env, jclass clazz) {
    (void) env;
    (void) clazz;
    ClearRemotePinnedSlot();
}

static void nativePushCurrentShm(JNIEnv *env, jclass clazz) {
    (void) env;
    (void) clazz;
    PushCurrentShm();
}

static jboolean nativeEnsureClientAllocatedShm(JNIEnv *env, jclass clazz) {
    (void) env;
    (void) clazz;
    return EnsureClientAllocatedShm() ? JNI_TRUE : JNI_FALSE;
}

static jboolean nativeEnsureLatestFrame(JNIEnv *env, jclass clazz) {
    (void) env;
    (void) clazz;
    return EnsureLatestFrameConverted() ? JNI_TRUE : JNI_FALSE;
}

static JNINativeMethod gMethods[] = {
        {"ping",                    "()Ljava/lang/String;",        reinterpret_cast<void *>(ping)},
        {"setupNativeCapturer",     "(II)Landroid/view/Surface;",  reinterpret_cast<void *>(nativeSetupNativeCapturer)},
        {"releaseNativeCapturer",   "()V",                         reinterpret_cast<void *>(nativeReleaseNativeCapturer)},
        {"setPreviewSurface",       "(Ljava/lang/Object;)V",       reinterpret_cast<void *>(nativeSetPreviewSurface)},
        {"setPreviewMinIntervalMs", "(I)V",                        reinterpret_cast<void *>(nativeSetPreviewMinIntervalMs)},
        {"shutdownPreview",         "()V",                         reinterpret_cast<void *>(nativeShutdownPreview)},
        {"getFrameBufferBitmap",    "()Landroid/graphics/Bitmap;", reinterpret_cast<void *>(nativeGetFrameBufferBitmap)},
        {"getFrameCount",           "()J",                         reinterpret_cast<void *>(nativeGetFrameCount)},
        {"blankFrame",              "(J)Z",                        reinterpret_cast<void *>(nativeBlankFrame)},
        {"describeReleaseStage",    "()Ljava/lang/String;",        reinterpret_cast<void *>(nativeDescribeReleaseStage)},
        {"clearRemotePinnedSlot",   "()V",                         reinterpret_cast<void *>(nativeClearRemotePinnedSlot)},
        {"pushCurrentShm",          "()V",                         reinterpret_cast<void *>(nativePushCurrentShm)},
        {"ensureClientAllocatedShm","()Z",                         reinterpret_cast<void *>(nativeEnsureClientAllocatedShm)},
        {"ensureLatestFrame",       "()Z",                         reinterpret_cast<void *>(nativeEnsureLatestFrame)},
};

static constexpr char kNativeBridgeClass[] = "com/aliothmoon/maameow/bridge/NativeBridgeLib";

JNIEXPORT jint JNICALL JNI_OnLoad(JavaVM *vm, void *reserved) {
    (void) reserved;

    JNIEnv *env = nullptr;
    if (vm->GetEnv(reinterpret_cast<void **>(&env), JNI_VERSION_1_6) != JNI_OK || !env) {
        return JNI_ERR;
    }

    jclass nativeLibClass = env->FindClass(kNativeBridgeClass);
    if (!nativeLibClass) {
        CheckJNIException(env, "FindClass(NativeBridgeLib)");
        return JNI_ERR;
    }

    if (env->RegisterNatives(
            nativeLibClass, gMethods,
            static_cast<jint>(sizeof(gMethods) / sizeof(gMethods[0]))) < 0) {
        CheckJNIException(env, "RegisterNatives(NativeBridgeLib)");
        env->DeleteLocalRef(nativeLibClass);
        return JNI_ERR;
    }

    InitShmNotifier(vm, env, nativeLibClass);
    if (!RegisterWorkerHostNatives(vm, env)) {
        LOGE("RegisterWorkerHostNatives failed");
    }
    env->DeleteLocalRef(nativeLibClass);
    return JNI_VERSION_1_6;
}

JNIEXPORT void JNICALL JNI_OnUnload(JavaVM *vm, void *reserved) {
    (void) reserved;

    JNIEnv *env = nullptr;
    if (vm->GetEnv(reinterpret_cast<void **>(&env), JNI_VERSION_1_6) == JNI_OK && env) {
        ShutdownPreview(env);
        ReleaseShmNotifier(env);
    }
}
