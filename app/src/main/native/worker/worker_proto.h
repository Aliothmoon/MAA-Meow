#ifndef MAAMEOW_WORKER_PROTO_H
#define MAAMEOW_WORKER_PROTO_H

// RemoteService ⟷ libmaacore_worker 的 socketpair 协议
// 两端总是同一构建、同一设备，数值按本机字节序直接拷贝

#include <cstddef>
#include <cstdint>
#include <cstring>
#include <string>
#include <string_view>
#include <vector>

namespace maameow::wproto {

inline constexpr uint32_t kMagic = 0x4B52574Du; // 'MWRK'
inline constexpr uint16_t kVersion = 1;
inline constexpr uint32_t kMaxPayload = 8u << 20;
inline constexpr size_t kMaxFdsPerFrame = 250; // SCM_MAX_FD = 253

// worker 固定 fd 号，其余 fd 在 main() 里全部关掉
inline constexpr int kFdCtrl = 3;
inline constexpr int kFdBridge = 4;
inline constexpr int kFdEvent = 5;
inline constexpr int kFdLifeline = 6;
inline constexpr int kFdStatus = 7;
inline constexpr int kFirstFreeFd = 7;

// worker 退出码；被信号终止与 127（exec 失败）由宿主按 waitpid 结果区分
inline constexpr int kExitOk = 0;
inline constexpr int kExitUncaught = 1;
inline constexpr int kExitLaunchFailed = 90;
inline constexpr int kExitHookUnsupported = 91;  // hook 装不上，多为虚拟机、精简 ROM，重试无用
inline constexpr int kExitCoreLoadFailed = 92;
// 启动失败原因写 stderr，宿主收集后带进启动失败详情与退出记录

// 三个通道共用帧头；event 通道上 type 固定 kCallback，req_id / status / fd_count 恒为 0
struct FrameHeader {
    uint32_t magic;
    uint16_t version;
    uint8_t type;
    uint8_t flags;
    uint32_t req_id;
    uint32_t payload_len;
    int32_t status;
    uint8_t fd_count;
    uint8_t reserved[3];
};
static_assert(sizeof(FrameHeader) == 24, "FrameHeader layout");

enum FrameFlag : uint8_t {
    kFlagResponse = 1,
    kFlagNoReply = 2,
    kFlagMore = 4, // fd 超过单帧上限时的续帧标记，续帧只带 fd
};

enum Status : int32_t {
    kOk = 0,
    kBadRequest = -1,
    kOrder = -2,       // 调用顺序不对（如 SetUserDir 之前调 LoadResource）
    kBusy = -3,        // 运行中拒绝
    kNoInstance = -4,
    kNotFound = -5,
    kFailed = -6,
    kTimeout = -7,     // 宿主本地生成：等响应超时
    kWorkerGone = -100, // 宿主本地生成：worker 已死
};

// ctrl：RemoteService → worker，worker 回 kFlagResponse
// 请求与响应的 payload 布局写在每项后面；→ 后是响应
enum CtrlType : uint8_t {
    kHello = 1,             // → i32 pid
    kPing,                  //
    kShutdown,              // kFlagNoReply，worker 直接 _exit(0)
    kAttachStatusPage,      // fd[0] 状态页
    kMountLayers,           // u32 n_clear, str[n_clear] 前缀, u32 n, MountEntry[n]
    kAttachShm,             // fd[0] 像素, fd[1] 控制页
    kDetachShm,             // i32 epoch（<0 表示不论 epoch）
    kSetLogPriority,        // i32，kFlagNoReply
    kSetLogTzOffset,        // i32 秒，kFlagNoReply

    kSetUserDir = 100,      // str → u8
    kGetVersion,            // → str
    kLoadResource,          // str → u8
    kCreateInstance,        // → u8
    kDestroyInstance,       //
    kHasInstance,           // → u8
    kSetInstanceOption,     // i32 key, str value → u8
    kAsyncConnect,          // str adb, str address, str config, u8 block → i32
    kSetConnectionExtras,   // str name, str extras
    kConnected,             // → u8
    kAppendTask,            // str type, str params, u32 n, MountEntry[n] → i32
    kSetTaskParams,         // i32 id, str params → u8
    kGetTasksList,          // → i32s
    kStart,                 // → u8
    kStop,                  // → u8
    kRunning,               // → u8
};

// bridge：worker → RemoteService，RemoteService 回 kFlagResponse（status 0 成功）
enum BridgeType : uint8_t {
    kTouch = 1,             // u8 InputAction, i32 x, i32 y, i32 contact, i32 display
    kKey,                   // u8 InputAction(down/up), i32 keycode, i32 display
    kStartApp,              // str package, i32 display, u8 force_stop
    kEnsureLatestFrame,     // → u8
};

enum InputAction : uint8_t {
    kDown = 0,
    kMove = 1,
    kUp = 2,
};

// event：worker → RemoteService，无响应
enum EventType : uint8_t {
    kCallback = 1,          // i32 msg, str json
};

// ── 挂载表 ──

enum MountKind : uint8_t {
    kPack = 1,  // vpath 映射到 pak 根；fd + offset/length（length 0 表示到文件尾）
    kFile,      // vpath 是单个只读文件
    kFixed,     // vpath 是 App 预开的输出 fd，语义见 FixedRole
    kLocal,     // vpath 前缀换算到 extra_path（worker 本地目录）
};

enum FixedRole : uint8_t {
    kRoleNone = 0,
    kAsstSlot0,
    kAsstSlot1,
    kAsstCtl,
    kCrashLog,
    kCoreLogSlot, // worker 自身日志环形槽：offset 为槽序（旧→新），length 为单段上限；不进 /maa_vfs
};

struct MountEntry {
    uint8_t kind = 0;
    uint8_t role = 0;
    int32_t fd_index = -1; // 指向消息附带的 fd 数组
    std::string vpath;
    std::string extra_path;
    uint64_t offset = 0;
    uint64_t length = 0;
};

// ── 状态页（4 KB 共享内存，RemoteService 分配，worker 写）──

inline constexpr uint32_t kStatusMagic = 0x54415453u; // 'STAT'
inline constexpr size_t kStatusPageSize = 4096;

enum BootStage : int32_t {
    kStageNone = 0,
    kStageMain = 1,
    kStageDlopenWorker = 2,
    kStageWorkerEntry = 3,
    kStageShadowHook = 4,
    kStageByteHook = 5,
    kStageCrashInit = 6,
    kStageDlopenCore = 7,
    kStageCtrlLoop = 8,
    kStageStatusAttached = 9,
    kStageHello = 10,
};

inline const char *BootStageName(int32_t stage) {
    switch (stage) {
        case kStageNone: return "none";
        case kStageMain: return "main";
        case kStageDlopenWorker: return "dlopen_worker";
        case kStageWorkerEntry: return "worker_entry";
        case kStageShadowHook: return "shadowhook";
        case kStageByteHook: return "bytehook";
        case kStageCrashInit: return "crash_init";
        case kStageDlopenCore: return "dlopen_core";
        case kStageCtrlLoop: return "ctrl_loop";
        case kStageStatusAttached: return "status_attached";
        case kStageHello: return "hello";
        default: return "unknown";
    }
}

struct StatusPage {
    uint32_t magic;
    uint32_t version;
    int32_t crash_signal;      // 0 表示未进入崩溃处理；只用原子内建读写
    int32_t boot_stage;        // BootStage，main.c 按偏移 12 写入
    int64_t crash_time_ms;     // CLOCK_MONOTONIC
};
static_assert(sizeof(StatusPage) <= kStatusPageSize, "StatusPage fits a page");
static_assert(offsetof(StatusPage, boot_stage) == 12, "boot_stage offset must match main.c");

// ── asst.ctl（32 字节，单次 pwrite）──

inline constexpr uint32_t kAsstCtlMagic = 0x4C544341u; // 'ACTL'

struct AsstCtl {
    uint32_t magic;
    uint32_t gen;
    uint32_t current;
    uint32_t reserved[4];
    uint32_t crc32; // 覆盖前 28 字节
};
static_assert(sizeof(AsstCtl) == 32, "AsstCtl layout");

// ── payload 编解码 ──

class Writer {
public:
    std::vector<uint8_t> buf;
    std::vector<int> fds; // 借用，发送后由调用方关闭

    Writer &u8(uint8_t v) { return raw(&v, 1); }
    Writer &i32(int32_t v) { return raw(&v, 4); }
    Writer &u32(uint32_t v) { return raw(&v, 4); }
    Writer &i64(int64_t v) { return raw(&v, 8); }
    Writer &u64(uint64_t v) { return raw(&v, 8); }
    Writer &boolean(bool v) { return u8(v ? 1 : 0); }

    Writer &str(std::string_view s) {
        u32(static_cast<uint32_t>(s.size()));
        return raw(s.data(), s.size());
    }

    Writer &i32s(const int32_t *v, size_t n) {
        u32(static_cast<uint32_t>(n));
        return raw(v, n * sizeof(int32_t));
    }

    // 附带一个 fd，payload 里记它在 fd 数组中的下标；fd < 0 记 -1
    Writer &fd(int f) {
        if (f < 0) return i32(-1);
        fds.push_back(f);
        return i32(static_cast<int32_t>(fds.size() - 1));
    }

    Writer &mount(const MountEntry &e) {
        u8(e.kind).u8(e.role).i32(e.fd_index);
        str(e.vpath).str(e.extra_path);
        return u64(e.offset).u64(e.length);
    }

    Writer &raw(const void *p, size_t n) {
        const auto *b = static_cast<const uint8_t *>(p);
        buf.insert(buf.end(), b, b + n);
        return *this;
    }
};

class Reader {
public:
    Reader(const uint8_t *data, size_t size) : p_(data), n_(size) {}

    explicit Reader(const std::vector<uint8_t> &v) : Reader(v.data(), v.size()) {}

    bool ok() const { return !failed_; }
    bool done() const { return !failed_ && pos_ == n_; }

    uint8_t u8() { return pod<uint8_t>(); }
    int32_t i32() { return pod<int32_t>(); }
    uint32_t u32() { return pod<uint32_t>(); }
    int64_t i64() { return pod<int64_t>(); }
    uint64_t u64() { return pod<uint64_t>(); }
    bool boolean() { return u8() != 0; }

    std::string str() {
        const uint32_t len = u32();
        if (!take(len)) return {};
        return std::string(reinterpret_cast<const char *>(p_ + pos_ - len), len);
    }

    std::vector<int32_t> i32s() {
        const uint32_t n = u32();
        if (n > (n_ - pos_) / sizeof(int32_t)) {
            failed_ = true;
            return {};
        }
        std::vector<int32_t> out(n);
        if (n > 0) std::memcpy(out.data(), p_ + pos_, n * sizeof(int32_t));
        pos_ += n * sizeof(int32_t);
        return out;
    }

    MountEntry mount() {
        MountEntry e;
        e.kind = u8();
        e.role = u8();
        e.fd_index = i32();
        e.vpath = str();
        e.extra_path = str();
        e.offset = u64();
        e.length = u64();
        return e;
    }

private:
    template<typename T>
    T pod() {
        T v{};
        if (take(sizeof(T))) std::memcpy(&v, p_ + pos_ - sizeof(T), sizeof(T));
        return v;
    }

    bool take(size_t len) {
        if (failed_ || len > n_ - pos_) {
            failed_ = true;
            return false;
        }
        pos_ += len;
        return true;
    }

    const uint8_t *p_;
    size_t n_;
    size_t pos_ = 0;
    bool failed_ = false;
};

} // namespace maameow::wproto

#endif // MAAMEOW_WORKER_PROTO_H
