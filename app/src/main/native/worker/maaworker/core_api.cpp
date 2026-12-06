#include "core_api.h"

#include "wlog.h"
#include "worker_wire.h"

#include <atomic>
#include <condition_variable>
#include <dlfcn.h>
#include <mutex>

namespace maameow::core {

namespace {

using Handle = void *;
using Callback = void (*)(int32_t, const char *, void *);

struct Api {
    uint8_t (*SetUserDir)(const char *);
    uint8_t (*LoadResource)(const char *);
    Handle (*CreateEx)(Callback, void *);
    void (*Destroy)(Handle);
    uint8_t (*SetInstanceOption)(Handle, int32_t, const char *);
    int32_t (*AsyncConnect)(Handle, const char *, const char *, const char *, uint8_t);
    void (*SetConnectionExtras)(const char *, const char *);
    uint8_t (*Connected)(Handle);
    int32_t (*AppendTask)(Handle, const char *, const char *);
    uint8_t (*SetTaskParams)(Handle, int32_t, const char *);
    uint64_t (*GetTasksList)(Handle, int32_t *, uint64_t);
    uint8_t (*Start)(Handle);
    uint8_t (*Stop)(Handle);
    uint8_t (*Running)(Handle);
    const char *(*GetVersion)();
};

Api g_api{};
std::atomic<bool> g_userdir_set{false};

std::mutex g_event_mu;

constexpr int32_t kSubTaskStart = 20001;
constexpr int32_t kSubTaskCompleted = 20002;
constexpr int kCallbackLogMax = 4096;

// MaaCore 回调线程上执行，不能抛异常
void OnCallback(int32_t msg, const char *json, void *) noexcept {
    // SubTask 起止占回调九成，asst.log 里已有
    if (msg != kSubTaskStart && msg != kSubTaskCompleted) {
        WLOGI("Callback: %d, %.*s", msg, kCallbackLogMax, json ? json : "");
    }
    wproto::Writer w;
    w.i32(msg).str(json ? json : "");
    std::lock_guard lock(g_event_mu);
    wproto::SendMessage(wproto::kFdEvent, wproto::kCallback, 0, 0, 0, w);
}

// ── 实例租约 ──
std::mutex g_lifecycle_mu;
std::mutex g_slot_mu;
std::condition_variable g_drained;
Handle g_handle = nullptr;
bool g_closing = false;
int g_active = 0;

Handle Acquire() {
    std::lock_guard lock(g_slot_mu);
    if (!g_handle || g_closing) return nullptr;
    ++g_active;
    return g_handle;
}

void Release() {
    std::lock_guard lock(g_slot_mu);
    if (--g_active == 0) g_drained.notify_all();
}

template<typename F>
bool With(F &&f) {
    Handle h = Acquire();
    if (!h) return false;
    f(h);
    Release();
    return true;
}

void DestroyLocked(const char *reason) {
    Handle h;
    {
        std::lock_guard lock(g_slot_mu);
        if (!g_handle || g_closing) return;
        g_closing = true;
        ++g_active;
        h = g_handle;
    }
    // Stop 在锁外：终态回调可能重入
    g_api.Stop(h);
    {
        std::unique_lock lock(g_slot_mu);
        --g_active;
        g_drained.wait(lock, [] { return g_active == 0; });
        g_handle = nullptr;
        g_closing = false;
    }
    WLOGI("AsstDestroy(%s)", reason);
    g_api.Destroy(h);
}

template<typename T>
bool Resolve(void *lib, const char *name, T *out, std::string *err) {
    *out = reinterpret_cast<T>(dlsym(lib, name));
    if (*out) return true;
    *err = std::string("dlsym ") + name;
    return false;
}

} // namespace

bool Load(const std::string &path, std::string *err) {
    void *lib = dlopen(path.c_str(), RTLD_NOW | RTLD_LOCAL);
    if (!lib) {
        const char *e = dlerror();
        *err = std::string("dlopen ") + path + ": " + (e ? e : "?");
        return false;
    }
    return Resolve(lib, "AsstSetUserDir", &g_api.SetUserDir, err) &&
           Resolve(lib, "AsstLoadResource", &g_api.LoadResource, err) &&
           Resolve(lib, "AsstCreateEx", &g_api.CreateEx, err) &&
           Resolve(lib, "AsstDestroy", &g_api.Destroy, err) &&
           Resolve(lib, "AsstSetInstanceOption", &g_api.SetInstanceOption, err) &&
           Resolve(lib, "AsstAsyncConnect", &g_api.AsyncConnect, err) &&
           Resolve(lib, "AsstSetConnectionExtras", &g_api.SetConnectionExtras, err) &&
           Resolve(lib, "AsstConnected", &g_api.Connected, err) &&
           Resolve(lib, "AsstAppendTask", &g_api.AppendTask, err) &&
           Resolve(lib, "AsstSetTaskParams", &g_api.SetTaskParams, err) &&
           Resolve(lib, "AsstGetTasksList", &g_api.GetTasksList, err) &&
           Resolve(lib, "AsstStart", &g_api.Start, err) &&
           Resolve(lib, "AsstStop", &g_api.Stop, err) &&
           Resolve(lib, "AsstRunning", &g_api.Running, err) &&
           Resolve(lib, "AsstGetVersion", &g_api.GetVersion, err);
}

const char *Version() {
    const char *v = g_api.GetVersion ? g_api.GetVersion() : nullptr;
    return v ? v : "";
}

bool SetUserDir(const std::string &path) {
    const bool ok = g_api.SetUserDir(path.c_str()) != 0;
    if (ok) g_userdir_set.store(true, std::memory_order_release);
    WLOGI("SetUserDir(%s) = %d", path.c_str(), ok);
    return ok;
}

bool UserDirSet() { return g_userdir_set.load(std::memory_order_acquire); }

bool LoadResource(const std::string &path) {
    const bool ok = g_api.LoadResource(path.c_str()) != 0;
    WLOGI("LoadResource(%s) = %d", path.c_str(), ok);
    return ok;
}

void SetConnectionExtras(const std::string &name, const std::string &extras) {
    g_api.SetConnectionExtras(name.c_str(), extras.c_str());
}

bool Create() {
    std::lock_guard lock(g_lifecycle_mu);
    DestroyLocked("recreate");
    Handle h = g_api.CreateEx(OnCallback, nullptr);
    {
        std::lock_guard slot(g_slot_mu);
        g_handle = h;
        g_closing = false;
    }
    WLOGI("CreateInstance = %d", h != nullptr);
    return h != nullptr;
}

void Destroy() {
    std::lock_guard lock(g_lifecycle_mu);
    DestroyLocked("DestroyInstance");
}

bool HasInstance() {
    std::lock_guard lock(g_slot_mu);
    return g_handle && !g_closing;
}

bool SetInstanceOption(int32_t key, const std::string &value, bool *ok) {
    return With([&](Handle h) { *ok = g_api.SetInstanceOption(h, key, value.c_str()) != 0; });
}

bool AsyncConnect(const std::string &adb, const std::string &address, const std::string &config,
                  bool block, int32_t *call_id) {
    return With([&](Handle h) {
        *call_id = g_api.AsyncConnect(h, adb.c_str(), address.c_str(), config.c_str(), block ? 1 : 0);
    });
}

bool Connected(bool *ok) {
    return With([&](Handle h) { *ok = g_api.Connected(h) != 0; });
}

bool AppendTask(const std::string &type, const std::string &params, int32_t *task_id) {
    return With([&](Handle h) { *task_id = g_api.AppendTask(h, type.c_str(), params.c_str()); });
}

bool SetTaskParams(int32_t id, const std::string &params, bool *ok) {
    return With([&](Handle h) { *ok = g_api.SetTaskParams(h, id, params.c_str()) != 0; });
}

bool GetTasksList(std::vector<int32_t> *ids) {
    return With([&](Handle h) {
        ids->assign(256, 0);
        const uint64_t n = g_api.GetTasksList(h, ids->data(), ids->size());
        ids->resize(n <= ids->size() ? static_cast<size_t>(n) : 0);
    });
}

bool Start(bool *ok) {
    return With([&](Handle h) { *ok = g_api.Start(h) != 0; });
}

bool Stop(bool *ok) {
    return With([&](Handle h) { *ok = g_api.Stop(h) != 0; });
}

bool Running(bool *ok) {
    return With([&](Handle h) { *ok = g_api.Running(h) != 0; });
}

} // namespace maameow::core
