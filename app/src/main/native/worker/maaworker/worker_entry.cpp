#include "core_api.h"
#include "crash_guard.h"
#include "frame_bridge.h"
#include "meowlog.h"
#include "vfs_hooks.h"
#include "vfs_table.h"
#include "wlog.h"
#include "worker_wire.h"

#include <algorithm>
#include <cerrno>
#include <cstdio>
#include <fcntl.h>
#include <mutex>
#include <sys/mman.h>
#include <thread>
#include <unistd.h>

using namespace maameow;
using wproto::Message;
using wproto::Reader;
using wproto::Writer;

namespace {

std::mutex g_ctrl_send_mu;
wproto::StatusPage *g_status_page = nullptr;

void SetBootStage(int32_t stage) {
    if (g_status_page) {
        __atomic_store_n(&g_status_page->boot_stage, stage, __ATOMIC_RELEASE);
    }
}

void Reply(const Message &req, int32_t status, const Writer &w = {}) {
    if (req.hdr.flags & wproto::kFlagNoReply) return;
    std::lock_guard lock(g_ctrl_send_mu);
    wproto::SendMessage(wproto::kFdCtrl, req.hdr.type, wproto::kFlagResponse, req.hdr.req_id, status, w);
}

void ReplyBool(const Message &req, bool v) { Reply(req, wproto::kOk, Writer().boolean(v)); }

bool ReadMounts(Reader &r, std::vector<wproto::MountEntry> *out) {
    const uint32_t n = r.u32();
    for (uint32_t i = 0; i < n && r.ok(); ++i) out->push_back(r.mount());
    return r.ok();
}

// 自身日志（含 MaaCore 的 logcat 输出）接到 App 交来的环形槽；meowlog 换掉 liblog 的 logger
void AttachCoreLogRing(std::vector<wproto::MountEntry> &entries, Message &msg) {
    std::vector<wproto::MountEntry> slots;
    auto it = std::stable_partition(entries.begin(), entries.end(), [](const wproto::MountEntry &e) {
        return !(e.kind == wproto::kFixed && e.role == wproto::kCoreLogSlot);
    });
    slots.assign(it, entries.end());
    entries.erase(it, entries.end());
    if (slots.empty()) return;
    std::sort(slots.begin(), slots.end(), [](const auto &a, const auto &b) { return a.offset < b.offset; });
    std::vector<int> fds;
    for (const auto &s: slots) {
        const int fd = msg.TakeFd(s.fd_index);
        if (fd >= 0) fds.push_back(fd);
    }
    const int64_t segment = static_cast<int64_t>(slots.front().length);
    if (!fds.empty() && !meowlog::AttachFdRing(fds.data(), static_cast<int>(fds.size()), segment,
                                               ANDROID_LOG_WARN, 0, true)) {
        WLOGW("attach core log ring failed");
    }
    // meowlog 自己 dup 了一份
    for (int fd: fds) close(fd);
}

void HandleMountLayers(Message &msg) {
    bool running = false;
    if (core::Running(&running) && running) {
        Reply(msg, wproto::kBusy);
        return;
    }
    Reader r(msg.payload);
    std::vector<std::string> clear;
    const uint32_t n_clear = r.u32();
    for (uint32_t i = 0; i < n_clear && r.ok(); ++i) clear.push_back(r.str());
    std::vector<wproto::MountEntry> entries;
    if (!ReadMounts(r, &entries) || !r.done()) {
        Reply(msg, wproto::kBadRequest);
        return;
    }
    AttachCoreLogRing(entries, msg);
    std::string err;
    if (!vfs::ApplyMounts(clear, entries, msg, &err)) {
        WLOGE("MountLayers: %s", err.c_str());
        Reply(msg, wproto::kFailed, Writer().str(err));
        return;
    }
    Reply(msg, wproto::kOk);
}

void HandleAttachStatusPage(Message &msg) {
    const int fd = msg.TakeFd(0);
    if (fd < 0) {
        Reply(msg, wproto::kFailed);
        return;
    }
    if (g_status_page) {
        close(fd);
        SetBootStage(wproto::kStageStatusAttached);
        Reply(msg, wproto::kOk);
        return;
    }
    void *p = mmap(nullptr, wproto::kStatusPageSize, PROT_READ | PROT_WRITE, MAP_SHARED, fd, 0);
    close(fd);
    if (p == MAP_FAILED) {
        Reply(msg, wproto::kFailed);
        return;
    }
    g_status_page = static_cast<wproto::StatusPage *>(p);
    crash::AttachStatusPage(p);
    SetBootStage(wproto::kStageStatusAttached);
    Reply(msg, wproto::kOk);
}

// MaaCore 调用：可能耗时（LoadResource、阻塞连接、Stop），各自在独立线程上执行
void HandleCore(Message msg) {
    const uint8_t type = msg.hdr.type;
    if (type != wproto::kGetVersion && type != wproto::kSetUserDir && !core::UserDirSet()) {
        Reply(msg, wproto::kOrder);
        return;
    }
    Reader r(msg.payload);
    bool ok = false;
    switch (type) {
        case wproto::kSetUserDir: {
            const std::string path = r.str();
            if (!r.done()) break;
            ReplyBool(msg, core::SetUserDir(path));
            return;
        }
        case wproto::kGetVersion:
            Reply(msg, wproto::kOk, Writer().str(core::Version()));
            return;
        case wproto::kLoadResource: {
            const std::string path = r.str();
            if (!r.done()) break;
            ReplyBool(msg, core::LoadResource(path));
            return;
        }
        case wproto::kCreateInstance:
            ReplyBool(msg, core::Create());
            return;
        case wproto::kDestroyInstance:
            core::Destroy();
            Reply(msg, wproto::kOk);
            return;
        case wproto::kHasInstance:
            ReplyBool(msg, core::HasInstance());
            return;
        case wproto::kSetInstanceOption: {
            const int32_t key = r.i32();
            const std::string value = r.str();
            if (!r.done()) break;
            if (!core::SetInstanceOption(key, value, &ok)) {
                Reply(msg, wproto::kNoInstance);
                return;
            }
            ReplyBool(msg, ok);
            return;
        }
        case wproto::kAsyncConnect: {
            const std::string adb = r.str(), address = r.str(), config = r.str();
            const bool block = r.boolean();
            if (!r.done()) break;
            int32_t id = 0;
            if (!core::AsyncConnect(adb, address, config, block, &id)) {
                Reply(msg, wproto::kNoInstance);
                return;
            }
            Reply(msg, wproto::kOk, Writer().i32(id));
            return;
        }
        case wproto::kSetConnectionExtras: {
            const std::string name = r.str(), extras = r.str();
            if (!r.done()) break;
            core::SetConnectionExtras(name, extras);
            Reply(msg, wproto::kOk);
            return;
        }
        case wproto::kConnected:
            if (!core::Connected(&ok)) Reply(msg, wproto::kNoInstance);
            else ReplyBool(msg, ok);
            return;
        case wproto::kAppendTask: {
            const std::string task_type = r.str(), params = r.str();
            std::vector<wproto::MountEntry> mounts;
            if (!ReadMounts(r, &mounts) || !r.done()) break;
            std::string err;
            if (!mounts.empty() && !vfs::ApplyMounts({}, mounts, msg, &err)) {
                WLOGE("AppendTask mounts: %s", err.c_str());
                Reply(msg, wproto::kFailed, Writer().str(err));
                return;
            }
            int32_t id = 0;
            if (!core::AppendTask(task_type, params, &id)) {
                Reply(msg, wproto::kNoInstance);
                return;
            }
            WLOGI("AppendTask(%s) = %d", task_type.c_str(), id);
            Reply(msg, wproto::kOk, Writer().i32(id));
            return;
        }
        case wproto::kSetTaskParams: {
            const int32_t id = r.i32();
            const std::string params = r.str();
            if (!r.done()) break;
            if (!core::SetTaskParams(id, params, &ok)) Reply(msg, wproto::kNoInstance);
            else ReplyBool(msg, ok);
            return;
        }
        case wproto::kGetTasksList: {
            std::vector<int32_t> ids;
            if (!core::GetTasksList(&ids)) Reply(msg, wproto::kNoInstance);
            else Reply(msg, wproto::kOk, Writer().i32s(ids.data(), ids.size()));
            return;
        }
        case wproto::kStart:
        case wproto::kStop:
        case wproto::kRunning: {
            const bool has = type == wproto::kStart ? core::Start(&ok)
                                                    : type == wproto::kStop ? core::Stop(&ok)
                                                                            : core::Running(&ok);
            if (type != wproto::kRunning) WLOGI("%s = %d", type == wproto::kStart ? "Start" : "Stop", ok);
            if (!has) Reply(msg, wproto::kNoInstance);
            else ReplyBool(msg, ok);
            return;
        }
        default:
            break;
    }
    Reply(msg, wproto::kBadRequest);
}

void Dispatch(Message msg) {
    Reader r(msg.payload);
    switch (msg.hdr.type) {
        case wproto::kHello:
            SetBootStage(wproto::kStageHello);
            Reply(msg, wproto::kOk, Writer().i32(getpid()));
            return;
        case wproto::kPing:
            Reply(msg, wproto::kOk);
            return;
        case wproto::kShutdown:
            WLOGI("shutdown requested");
            _exit(wproto::kExitOk);
        case wproto::kAttachStatusPage:
            HandleAttachStatusPage(msg);
            return;
        case wproto::kMountLayers:
            HandleMountLayers(msg);
            return;
        case wproto::kAttachShm: {
            const int px = msg.TakeFd(0), ct = msg.TakeFd(1);
            Reply(msg, frame::AttachShm(px, ct) ? wproto::kOk : wproto::kFailed);
            return;
        }
        case wproto::kDetachShm:
            frame::DetachShm(r.i32());
            Reply(msg, wproto::kOk);
            return;
        case wproto::kSetLogPriority:
            meowlog::SetMinPriority(r.i32());
            Reply(msg, wproto::kOk);
            return;
        case wproto::kSetLogTzOffset:
            meowlog::SetTzOffsetSeconds(r.i32());
            Reply(msg, wproto::kOk);
            return;
        default:
            if (msg.hdr.type >= wproto::kSetUserDir && msg.hdr.type <= wproto::kRunning) {
                std::thread(HandleCore, std::move(msg)).detach();
                return;
            }
            Reply(msg, wproto::kBadRequest);
    }
}

// 宿主（RemoteService）退出时写端随之关闭，读到 EOF 立即退出
void WatchLifeline() {
    char c;
    for (;;) {
        const ssize_t n = read(wproto::kFdLifeline, &c, 1);
        if (n > 0 || (n < 0 && errno == EINTR)) continue;
        WLOGW("lifeline closed, exiting");
        _exit(wproto::kExitOk);
    }
}

} // namespace

extern "C" __attribute__((visibility("default"))) int MaaWorkerMain(const char *lib_dir, void *status_page) {
    if (status_page) {
        g_status_page = static_cast<wproto::StatusPage *>(status_page);
        crash::AttachStatusPage(status_page);
    }
    SetBootStage(wproto::kStageWorkerEntry);
    WLOGI("worker start pid=%d lib_dir=%s", getpid(), lib_dir);
    if (fcntl(wproto::kFdLifeline, F_GETFD) >= 0) std::thread(WatchLifeline).detach();

    std::string err;
    if (!vfs::InstallHooks(&err, SetBootStage)) {
        WLOGE("InstallHooks: %s", err.c_str());
        fprintf(stderr, "InstallHooks: %s\n", err.c_str());
        return wproto::kExitHookUnsupported;
    }
    SetBootStage(wproto::kStageDlopenCore);
    if (!core::Load(std::string(lib_dir) + "/libMaaCore.so", &err)) {
        WLOGE("load MaaCore: %s", err.c_str());
        fprintf(stderr, "load MaaCore: %s\n", err.c_str());
        return wproto::kExitCoreLoadFailed;
    }
    WLOGI("MaaCore %s loaded", core::Version());
    SetBootStage(wproto::kStageCtrlLoop);

    for (;;) {
        Message msg;
        const auto rc = wproto::RecvMessage(wproto::kFdCtrl, &msg);
        if (rc != wproto::RecvResult::kOk) {
            WLOGW("ctrl %s, exiting", rc == wproto::RecvResult::kEof ? "closed" : "broken");
            _exit(wproto::kExitOk);
        }
        Dispatch(std::move(msg));
    }
}
