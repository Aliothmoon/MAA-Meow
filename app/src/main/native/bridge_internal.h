#ifndef BRIDGE_INTERNAL_H
#define BRIDGE_INTERNAL_H

#include "bridge.h"

#include <android/log.h>
#include <unistd.h>

#define LOG_TAG "LibBridge"

#ifdef NDEBUG
#define LOGD(...) ((void) 0)
#else
#define LOGD(...) __android_log_print(ANDROID_LOG_DEBUG, LOG_TAG, __VA_ARGS__)
#endif

#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, LOG_TAG, __VA_ARGS__)
#define LOGW(...) __android_log_print(ANDROID_LOG_WARN, LOG_TAG, __VA_ARGS__)
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, LOG_TAG, __VA_ARGS__)

struct ScopedJniEnv {
    JavaVM *vm = nullptr;
    JNIEnv *env = nullptr;
    bool attached = false;

    explicit ScopedJniEnv(JavaVM *jvm) : vm(jvm) {
        if (!vm) return;
        if (vm->GetEnv(reinterpret_cast<void **>(&env), JNI_VERSION_1_6) != JNI_OK) {
            if (vm->AttachCurrentThreadAsDaemon(&env, nullptr) == JNI_OK && env) {
                attached = true;
            } else {
                env = nullptr;
            }
        }
    }

    ~ScopedJniEnv() {
        if (attached && vm) {
            vm->DetachCurrentThread();
        }
    }

    ScopedJniEnv(const ScopedJniEnv &) = delete;
    ScopedJniEnv &operator=(const ScopedJniEnv &) = delete;
};

struct ThreadLocalJniEnv {
    JavaVM *bound_vm = nullptr;
    JNIEnv *env = nullptr;
    bool attached = false;

    JNIEnv *Get(JavaVM *jvm) {
        if (!jvm) return nullptr;
        if (env && bound_vm == jvm) return env;
        bound_vm = jvm;
        if (jvm->GetEnv(reinterpret_cast<void **>(&env), JNI_VERSION_1_6) != JNI_OK) {
            if (jvm->AttachCurrentThreadAsDaemon(&env, nullptr) == JNI_OK && env) {
                attached = true;
                LOGI("ThreadLocalJniEnv: attached thread %d", gettid());
            } else {
                env = nullptr;
                LOGE("ThreadLocalJniEnv: attach failed for thread %d", gettid());
            }
        }
        return env;
    }

    ~ThreadLocalJniEnv() {
        if (attached && bound_vm) {
            LOGI("ThreadLocalJniEnv: detaching thread %d", gettid());
            bound_vm->DetachCurrentThread();
        }
    }
};

#endif // BRIDGE_INTERNAL_H
