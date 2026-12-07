// WorkerHost 的 JNI 胶水，编进 libbridge（特权进程）
#include "worker_host_jni.h"

#include "bridge_capture.h"
#include "bridge_internal.h"
#include "debug_watcher.h"
#include "worker_host.h"

#include <cstdio>
#include <cstring>
#include <dlfcn.h>
#include <mutex>

namespace {

using namespace maameow;

constexpr char kClass[] = "com/aliothmoon/maameow/bridge/WorkerHostLib";

JavaVM *g_vm = nullptr;
jclass g_cls = nullptr;
jmethodID g_on_event = nullptr;
jmethodID g_on_touch = nullptr;
jmethodID g_on_key = nullptr;
jmethodID g_on_start_app = nullptr;
jmethodID g_on_exit = nullptr;
jmethodID g_on_debug = nullptr;

whost::WorkerHost g_host;

JNIEnv *Env() {
    // 宿主的读线程常驻，每个线程附着一次
    thread_local ThreadLocalJniEnv attacher;
    return attacher.Get(g_vm);
}

jbyteArray ToBytes(JNIEnv *env, const void *data, size_t len) {
    jbyteArray arr = env->NewByteArray(static_cast<jsize>(len));
    if (arr && len > 0) env->SetByteArrayRegion(arr, 0, static_cast<jsize>(len), static_cast<const jbyte *>(data));
    return arr;
}

std::vector<uint8_t> FromBytes(JNIEnv *env, jbyteArray arr) {
    std::vector<uint8_t> out;
    if (!arr) return out;
    out.resize(static_cast<size_t>(env->GetArrayLength(arr)));
    if (!out.empty()) env->GetByteArrayRegion(arr, 0, static_cast<jsize>(out.size()), reinterpret_cast<jbyte *>(out.data()));
    return out;
}

struct JniListener : whost::Listener {
    void OnEvent(int32_t msg, std::string_view json) override {
        JNIEnv *env = Env();
        if (!env) return;
        // json 按字节交给 Java 解码：NewStringUTF 要的是 modified UTF-8
        jbyteArray arr = ToBytes(env, json.data(), json.size());
        if (!arr) {
            // 分配失败留着待处理异常再调 Java 违反 JNI 规范，CheckJNI 下会 abort
            env->ExceptionClear();
            return;
        }
        env->CallStaticVoidMethod(g_cls, g_on_event, msg, arr);
        CheckJNIException(env, "WorkerHostLib.onEvent");
        env->DeleteLocalRef(arr);
    }

    int32_t OnBridge(uint8_t type, wproto::Reader &req, wproto::Writer *resp) override {
        if (type == wproto::kEnsureLatestFrame) {
            resp->boolean(EnsureLatestFrameConverted());
            return wproto::kOk;
        }
        JNIEnv *env = Env();
        if (!env) return wproto::kFailed;
        jboolean ok = JNI_FALSE;
        switch (type) {
            case wproto::kTouch: {
                const uint8_t action = req.u8();
                const int32_t x = req.i32(), y = req.i32(), contact = req.i32(), display = req.i32();
                if (!req.done()) return wproto::kBadRequest;
                ok = env->CallStaticBooleanMethod(g_cls, g_on_touch, action, x, y, contact, display);
                break;
            }
            case wproto::kKey: {
                const uint8_t action = req.u8();
                const int32_t key = req.i32(), display = req.i32();
                if (!req.done()) return wproto::kBadRequest;
                ok = env->CallStaticBooleanMethod(g_cls, g_on_key, action, key, display);
                break;
            }
            case wproto::kStartApp: {
                const std::string pkg = req.str();
                const int32_t display = req.i32();
                const bool force = req.boolean();
                if (!req.done()) return wproto::kBadRequest;
                jstring jpkg = env->NewStringUTF(pkg.c_str());
                ok = env->CallStaticBooleanMethod(g_cls, g_on_start_app, jpkg, display, force);
                env->DeleteLocalRef(jpkg);
                break;
            }
            default:
                return wproto::kBadRequest;
        }
        if (CheckJNIException(env, "WorkerHostLib bridge upcall")) return wproto::kFailed;
        return ok ? wproto::kOk : wproto::kFailed;
    }

    void OnExit(const whost::ExitInfo &info) override {
        JNIEnv *env = Env();
        if (!env) return;
        // stderr 是任意字节，不走 NewStringUTF
        jbyteArray err = ToBytes(env, info.stderr_tail.data(), info.stderr_tail.size());
        if (!err) env->ExceptionClear();
        env->CallStaticVoidMethod(g_cls, g_on_exit, info.pid, info.signaled, info.value,
                                  static_cast<jint>(info.reason), err);
        CheckJNIException(env, "WorkerHostLib.onWorkerExit");
        if (err) env->DeleteLocalRef(err);
    }
};

JniListener g_listener;

// worker 可执行文件与 libmaaworker 和本库同目录（nativeLibraryDir）
std::string LibDir() {
    Dl_info info{};
    if (!dladdr(reinterpret_cast<void *>(&RegisterWorkerHostNatives), &info) || !info.dli_fname) return {};
    std::string path(info.dli_fname);
    const size_t slash = path.rfind('/');
    return slash == std::string::npos ? std::string() : path.substr(0, slash);
}

std::mutex g_start_failure_mu;
std::string g_start_failure; // JSON

void JsonStr(std::string *out, const std::string &s) {
    *out += '"';
    for (unsigned char c: s) {
        if (c == '"' || c == '\\') {
            *out += '\\';
            *out += static_cast<char>(c);
        } else if (c < 0x20) {
            char buf[8];
            snprintf(buf, sizeof(buf), "\\u%04x", c);
            *out += buf;
        } else {
            *out += static_cast<char>(c);
        }
    }
    *out += '"';
}

void SetStartFailure(const std::string &err, const whost::ExitInfo &exit) {
    std::string json = "{\"error\":";
    JsonStr(&json, err);
    if (exit.pid > 0) {
        json += ",\"signaled\":" + std::string(exit.signaled ? "true" : "false") +
                ",\"value\":" + std::to_string(exit.value) +
                ",\"reason\":" + std::to_string(static_cast<int>(exit.reason));
    }
    json += '}';
    std::lock_guard lock(g_start_failure_mu);
    g_start_failure = std::move(json);
}

jint NativeStart(JNIEnv *, jclass) {
    const std::string lib_dir = LibDir();
    whost::ExitInfo exit;
    if (lib_dir.empty()) {
        LOGE("WorkerHost: cannot locate native library dir");
        SetStartFailure("cannot locate native library dir", exit);
        return -1;
    }
    std::string err;
    if (!g_host.Start(lib_dir, &g_listener, whost::HostOptions{}, &err, &exit)) {
        LOGE("WorkerHost start failed: %s", err.c_str());
        SetStartFailure(err, exit);
        return -1;
    }
    // 握手后到这里之间秒退的，详情以退出记录为准
    const pid_t pid = g_host.Pid();
    if (pid <= 0) {
        SetStartFailure("worker exited right after handshake", exit);
        return -1;
    }
    {
        std::lock_guard lock(g_start_failure_mu);
        g_start_failure.clear();
    }
    return pid;
}

jbyteArray NativeLastStartFailure(JNIEnv *env, jclass) {
    std::lock_guard lock(g_start_failure_mu);
    if (g_start_failure.empty()) return nullptr;
    return ToBytes(env, g_start_failure.data(), g_start_failure.size());
}

jbyteArray NativeCall(JNIEnv *env, jclass, jint type, jbyteArray jpayload, jintArray jfds, jint timeout_ms) {
    const std::vector<uint8_t> payload = FromBytes(env, jpayload);
    std::vector<int> fds;
    if (jfds) {
        fds.resize(static_cast<size_t>(env->GetArrayLength(jfds)));
        if (!fds.empty()) env->GetIntArrayRegion(jfds, 0, static_cast<jsize>(fds.size()), fds.data());
    }
    const whost::Reply r = g_host.Call(static_cast<uint8_t>(type), payload, fds, timeout_ms);
    std::vector<uint8_t> out(4 + r.payload.size());
    std::memcpy(out.data(), &r.status, 4);
    if (!r.payload.empty()) std::memcpy(out.data() + 4, r.payload.data(), r.payload.size());
    return ToBytes(env, out.data(), out.size());
}

void NativePost(JNIEnv *env, jclass, jint type, jbyteArray jpayload) {
    g_host.Post(static_cast<uint8_t>(type), FromBytes(env, jpayload));
}

void NativeShutdown(JNIEnv *, jclass, jint grace_ms) { g_host.Shutdown(grace_ms); }

void NativeKill(JNIEnv *, jclass) { g_host.Kill(); }

jint NativePid(JNIEnv *, jclass) { return g_host.Pid(); }

void NativeStartDebugWatch(JNIEnv *env, jclass, jstring jroot) {
    const char *root = jroot ? env->GetStringUTFChars(jroot, nullptr) : nullptr;
    if (!root) return;
    std::string path(root);
    env->ReleaseStringUTFChars(jroot, root);
    whost::StartDebugWatcher(path, [] {
        JNIEnv *e = Env();
        if (!e) return;
        e->CallStaticVoidMethod(g_cls, g_on_debug);
        CheckJNIException(e, "WorkerHostLib.onDebugChanged");
    });
}

const JNINativeMethod kMethods[] = {
        {"start",    "()I",                   reinterpret_cast<void *>(NativeStart)},
        {"lastStartFailure", "()[B",          reinterpret_cast<void *>(NativeLastStartFailure)},
        {"call",     "(I[B[II)[B",            reinterpret_cast<void *>(NativeCall)},
        {"post",     "(I[B)V",                reinterpret_cast<void *>(NativePost)},
        {"shutdown", "(I)V",                  reinterpret_cast<void *>(NativeShutdown)},
        {"kill",     "()V",                   reinterpret_cast<void *>(NativeKill)},
        {"pid",      "()I",                   reinterpret_cast<void *>(NativePid)},
        {"startDebugWatch", "(Ljava/lang/String;)V", reinterpret_cast<void *>(NativeStartDebugWatch)},
};

} // namespace

bool RegisterWorkerHostNatives(JavaVM *vm, JNIEnv *env) {
    g_vm = vm;
    jclass cls = env->FindClass(kClass);
    if (!cls) {
        CheckJNIException(env, "FindClass(WorkerHostLib)");
        return false;
    }
    g_cls = static_cast<jclass>(env->NewGlobalRef(cls));
    env->DeleteLocalRef(cls);
    g_on_event = env->GetStaticMethodID(g_cls, "onEvent", "(I[B)V");
    g_on_touch = env->GetStaticMethodID(g_cls, "onTouch", "(IIIII)Z");
    g_on_key = env->GetStaticMethodID(g_cls, "onKey", "(III)Z");
    g_on_start_app = env->GetStaticMethodID(g_cls, "onStartApp", "(Ljava/lang/String;IZ)Z");
    g_on_exit = env->GetStaticMethodID(g_cls, "onWorkerExit", "(IZII[B)V");
    g_on_debug = env->GetStaticMethodID(g_cls, "onDebugChanged", "()V");
    if (CheckJNIException(env, "GetStaticMethodID(WorkerHostLib)") || !g_on_event || !g_on_touch ||
        !g_on_key || !g_on_start_app || !g_on_exit || !g_on_debug) {
        return false;
    }
    return env->RegisterNatives(g_cls, kMethods, sizeof(kMethods) / sizeof(kMethods[0])) == 0;
}
