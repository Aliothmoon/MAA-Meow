#ifndef MAAMEOW_WORKER_HOST_H
#define MAAMEOW_WORKER_HOST_H

#include "worker_wire.h"

#include <cstdint>
#include <memory>
#include <mutex>
#include <string>
#include <string_view>
#include <sys/types.h>
#include <vector>

// RemoteService 侧的 worker 宿主：拉起、ctrl 多路复用、事件读取、bridge 服务、退出归因与存活检测
// 不依赖 JNI，libbridge 用薄胶水把 Listener 接到 Java
namespace maameow::whost {

enum class ExitReason : int32_t {
    kNone = 0,
    kShutdown = 1,  // 请求退出后超时被 SIGKILL
    kCrashHang = 2, // 进入崩溃处理后迟迟不退出
    kHang = 3,      // 心跳超时
    kKilled = 4,    // 宿主主动杀掉
};

struct ExitInfo {
    pid_t pid = -1;
    bool signaled = false;
    int value = 0; // 信号值或退出码
    ExitReason reason = ExitReason::kNone; // 只在进程确实被 SIGKILL 时非 kNone
    std::string stderr_tail;
};

class Listener {
public:
    virtual ~Listener() = default;
    virtual void OnEvent(int32_t msg, std::string_view json) = 0;
    // bridge 请求，返回 status，响应 payload 写进 resp
    virtual int32_t OnBridge(uint8_t type, wproto::Reader &req, wproto::Writer *resp) = 0;
    virtual void OnExit(const ExitInfo &info) = 0;
};

struct HostOptions {
    int ready_timeout_ms = 30000;
    int heartbeat_interval_ms = 5000;
    int heartbeat_timeout_ms = 15000;
    int crash_hang_ms = 3000;
};

struct Reply {
    int32_t status = wproto::kWorkerGone;
    std::vector<uint8_t> payload;
};

class Session;

class WorkerHost {
public:
    // 已有 worker 在跑时返回 false；握手失败且等到进程退出时填 exit（pid > 0）
    bool Start(const std::string &lib_dir, Listener *listener, const HostOptions &opts, std::string *err,
               ExitInfo *exit = nullptr);

    // 阻塞到响应、超时（timeout_ms <= 0 不限）或 worker 死亡；fd 只借用
    Reply Call(uint8_t type, const std::vector<uint8_t> &payload, const std::vector<int> &fds, int timeout_ms);
    void Post(uint8_t type, const std::vector<uint8_t> &payload); // kFlagNoReply

    void Shutdown(int grace_ms);
    void Kill();

    pid_t Pid();
    bool Alive();

private:
    std::shared_ptr<Session> Current();

    std::mutex start_mu_; // 串行启动；握手期间不占 mu_，Kill / Shutdown / Pid 不被卡住
    std::mutex mu_;
    std::shared_ptr<Session> session_;
};

std::string FormatProcStatus(std::string_view status_text);
std::string ReadProcDiag(pid_t pid);

} // namespace maameow::whost

#endif // MAAMEOW_WORKER_HOST_H
