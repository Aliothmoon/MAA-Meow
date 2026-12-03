#include "vfs_hooks.h"

#include <android/log.h>
#include <cstdint>
#include <jni.h>
#include <string>

// :maacore 专用（T8 随 :maacore 删除）；pak 读取的 JNI 在 libmaapak

namespace {

std::string FromJString(JNIEnv *env, jstring s) {
    if (!s) return {};
    const char *chars = env->GetStringUTFChars(s, nullptr);
    if (!chars) return {};
    std::string out(chars);
    env->ReleaseStringUTFChars(s, chars);
    return out;
}

jboolean nativeInit(JNIEnv *env, jclass,
                    jint baseApkFd,
                    jlong basePackOffset,
                    jlong basePackSize,
                    jstring jOverlayPackPath) {
    if (baseApkFd < 0 || basePackOffset < 0 || basePackSize <= 0) {
        return JNI_FALSE;
    }
    const bool ok = maavfs::InitVfs(
            static_cast<int>(baseApkFd),
            static_cast<uint64_t>(basePackOffset),
            static_cast<uint64_t>(basePackSize),
            FromJString(env, jOverlayPackPath));
    return ok ? JNI_TRUE : JNI_FALSE;
}

JNINativeMethod gMethods[] = {
        {"nativeInit", "(IJJLjava/lang/String;)Z", reinterpret_cast<void *>(nativeInit)},
};

} // namespace

JNIEXPORT jint JNICALL JNI_OnLoad(JavaVM *vm, void *) {
    JNIEnv *env = nullptr;
    if (vm->GetEnv(reinterpret_cast<void **>(&env), JNI_VERSION_1_6) != JNI_OK || !env) {
        return JNI_ERR;
    }
    jclass cls = env->FindClass("com/aliothmoon/maameow/vfs/NativeVfsLib");
    if (!cls) {
        __android_log_print(ANDROID_LOG_ERROR, "MaaVfsJni", "FindClass(NativeVfsLib) failed");
        return JNI_ERR;
    }
    const jint rc = env->RegisterNatives(cls, gMethods, 1);
    env->DeleteLocalRef(cls);
    return rc < 0 ? JNI_ERR : JNI_VERSION_1_6;
}
