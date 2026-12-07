#include "worker_host.h"

#include "worker_spawn.h"

#include <android/log.h>
#include <algorithm>
#include <android/sharedmem.h>
#include <atomic>
#include <cerrno>
#include <chrono>
#include <condition_variable>
#include <csignal>
#include <cstring>
#include <fcntl.h>
#include <poll.h>
#include <ctime>
#include <sys/mman.h>
#include <sys/wait.h>
#include <thread>
#include <unistd.h>
#include <unordered_map>

#define TAG "WorkerHost"
#define HLOGI(...) __android_log_print(ANDROID_LOG_INFO, TAG, __VA_ARGS__)
#define HLOGW(...) __android_log_print(ANDROID_LOG_WARN, TAG, __VA_ARGS__)

namespace maameow::whost {

namespace {

int64_t MonoMs() {
    timespec ts{};
    clock_gettime(CLOCK_MONOTONIC, &ts);
    return ts.tv_sec * 1000 + ts.tv_nsec / 1000000;
}

struct Pending {
    bool done = false;
    Reply reply;
};

constexpr size_t kStderrTailBytes = 2048;
constexpr int kDrainWaitMs = 2000;

// 多行压成一行，进日志与启动失败详情
std::string OneLine(std::string s) {
    while (!s.empty() && (s.back() == '\n' || s.back() == '\r' || s.back() == ' ')) s.pop_back();
    std::string out;
    for (char c: s) {
        if (c == '\n') out += " | ";
        else if (c != '\r') out += c;
    }
    return out;
}

} // namespace

// 一个 worker 进程的全部状态；各线程持有 shared_ptr，最后一个退出时关 fd
class Session : public std::enable_shared_from_this<Session> {
public:
    SpawnedWorker w;
    Listener *listener = nullptr;
    HostOptions opts;
    wproto::StatusPage *page = nullptr;

    std::mutex send_mu;
    std::mutex mu;
    std::condition_variable cv;
    std::unordered_map<uint32_t, std::shared_ptr<Pending>> pending;
    uint32_t next_id = 0;
    bool dead = false;           // ctrl 不可用
    bool ready = false;          // kHello 已完成，之后才做心跳检测
    bool exited = false;         // 已确认进程退出（尚未回收或已回收）
    bool events_drained = false;
    uint32_t ping_id = 0;
    int64_t ping_sent_ms = 0;
    int64_t last_ping_ms = 0;
    int64_t ping_blocked_ms = 0;  // 发送锁一直被占、ping 发不出去的起点
    std::atomic<int32_t> reason{0};
    int err_fd = -1;
    std::string err_tail;
    bool err_drained = false;
    bool reaped = false;
    ExitInfo exit_info;

    ~Session() {
        CloseWorkerFds(&w);
        if (err_fd >= 0) close(err_fd);
        if (page) munmap(page, wproto::kStatusPageSize);
    }

    void MarkDead() {
        std::lock_guard lock(mu);
        dead = true;
        for (auto &[_, p]: pending) {
            p->done = true;
            p->reply = Reply{};
        }
        pending.clear();
        cv.notify_all();
    }

    // 只在进程未回收前发信号，避免误杀复用的 pid
    void KillWith(ExitReason r) {
        std::lock_guard lock(mu);
        if (exited) return;
        int32_t expected = 0;
        reason.compare_exchange_strong(expected, static_cast<int32_t>(r));
        kill(w.pid, SIGKILL);
    }

    Reply Call(uint8_t type, const std::vector<uint8_t> &payload, const std::vector<int> &fds, int timeout_ms) {
        auto p = std::make_shared<Pending>();
        uint32_t id;
        {
            std::lock_guard lock(mu);
            if (dead) return {};
            id = ++next_id;
            pending[id] = p;
        }
        bool sent;
        {
            std::lock_guard lock(send_mu);
            sent = wproto::SendMessage(w.ctrl, type, 0, id, 0, payload.data(), payload.size(), fds.data(), fds.size());
        }
        std::unique_lock lock(mu);
        if (!sent) {
            pending.erase(id);
            return {};
        }
        auto ready = [&] { return p->done; };
        if (timeout_ms <= 0) {
            cv.wait(lock, ready);
        } else if (!cv.wait_for(lock, std::chrono::milliseconds(timeout_ms), ready)) {
            pending.erase(id);
            Reply r;
            r.status = wproto::kTimeout;
            return r;
        }
        return std::move(p->reply);
    }

    void Post(uint8_t type, const std::vector<uint8_t> &payload) {
        std::lock_guard lock(send_mu);
        wproto::SendMessage(w.ctrl, type, wproto::kFlagNoReply, 0, 0, payload.data(), payload.size(), nullptr, 0);
    }

    // worker 不读 ctrl 时发送缓冲会满：小消息只在立刻写得进去时发，不阻塞
    bool CtrlWritable() {
        pollfd pfd{w.ctrl, POLLOUT, 0};
        return poll(&pfd, 1, 0) == 1 && (pfd.revents & POLLOUT);
    }

    // worker 卡死且 ctrl 发送缓冲满时，别的调用会一直占着 send_mu，关停与心跳不能跟着卡
    bool TryPost(uint8_t type) {
        std::unique_lock lock(send_mu, std::try_to_lock);
        if (!lock.owns_lock() || !CtrlWritable()) return false;
        return wproto::SendMessage(w.ctrl, type, wproto::kFlagNoReply, 0, 0, nullptr, 0, nullptr, 0);
    }

    void CtrlReader() {
        for (;;) {
            wproto::Message m;
            if (wproto::RecvMessage(w.ctrl, &m) != wproto::RecvResult::kOk) break;
            if (!(m.hdr.flags & wproto::kFlagResponse)) continue;
            std::lock_guard lock(mu);
            if (m.hdr.req_id == ping_id) {
                ping_id = 0;
                continue;
            }
            auto it = pending.find(m.hdr.req_id);
            if (it == pending.end()) continue;
            it->second->done = true;
            it->second->reply.status = m.hdr.status;
            it->second->reply.payload = std::move(m.payload);
            pending.erase(it);
            cv.notify_all();
        }
        MarkDead();
        // 进程退出时 ctrl 跟着断，退出确认很快就到；断了进程却还在（协议错乱）就再也管不了它，杀掉
        std::unique_lock lock(mu);
        if (!cv.wait_for(lock, std::chrono::seconds(1), [&] { return exited; })) {
            lock.unlock();
            HLOGW("worker %d ctrl broken while alive, killing", w.pid);
            KillWith(ExitReason::kKilled);
        }
    }

    void EventReader() {
        for (;;) {
            wproto::Message m;
            if (wproto::RecvMessage(w.event, &m) != wproto::RecvResult::kOk) break;
            if (m.hdr.type != wproto::kCallback) continue;
            wproto::Reader r(m.payload);
            const int32_t msg = r.i32();
            const std::string json = r.str();
            if (r.ok()) listener->OnEvent(msg, json);
        }
        std::lock_guard lock(mu);
        events_drained = true;
        cv.notify_all();
    }

    // 只留末尾；孙进程继承了 stderr 时等不到 EOF，worker 退出后最多再读 kDrainWaitMs
    void StderrReader() {
        char buf[512];
        int64_t exited_ms = 0;
        for (;;) {
            {
                std::lock_guard lock(mu);
                if (exited && exited_ms == 0) exited_ms = MonoMs();
            }
            if (exited_ms != 0 && MonoMs() - exited_ms > kDrainWaitMs) break;
            pollfd pfd{err_fd, POLLIN, 0};
            const int pr = poll(&pfd, 1, 500);
            if (pr < 0 && errno == EINTR) continue;
            if (pr < 0) break;
            if (pr == 0) {
                if (exited_ms != 0) break;
                continue;
            }
            const ssize_t n = read(err_fd, buf, sizeof(buf));
            if (n < 0 && errno == EINTR) continue;
            if (n <= 0) break;
            std::lock_guard lock(mu);
            err_tail.append(buf, static_cast<size_t>(n));
            if (err_tail.size() > kStderrTailBytes) err_tail.erase(0, err_tail.size() - kStderrTailBytes);
        }
        std::lock_guard lock(mu);
        err_drained = true;
        cv.notify_all();
    }

    void BridgeServer() {
        for (;;) {
            wproto::Message m;
            if (wproto::RecvMessage(w.bridge, &m) != wproto::RecvResult::kOk) return;
            wproto::Reader r(m.payload);
            wproto::Writer resp;
            const int32_t st = listener->OnBridge(m.hdr.type, r, &resp);
            wproto::SendMessage(w.bridge, m.hdr.type, wproto::kFlagResponse, m.hdr.req_id, st, resp);
        }
    }

    void Waiter() {
        // 先 WNOWAIT 确认退出、置 exited，再回收：之后不会再对这个 pid 发信号
        siginfo_t si{};
        int rc;
        do {
            rc = waitid(P_PID, static_cast<id_t>(w.pid), &si, WEXITED | WNOWAIT);
        } while (rc < 0 && errno == EINTR);
        {
            std::lock_guard lock(mu);
            exited = true;
            cv.notify_all();
        }
        int status = 0;
        pid_t r;
        do {
            r = waitpid(w.pid, &status, 0);
        } while (r < 0 && errno == EINTR);

        ExitInfo info;
        info.pid = w.pid;
        if (r == w.pid && WIFSIGNALED(status)) {
            info.signaled = true;
            info.value = WTERMSIG(status);
        } else if (r == w.pid && WIFEXITED(status)) {
            info.value = WEXITSTATUS(status);
        } else {
            info.value = -1;
        }
        // 自己先退了、宿主随后才补的 SIGKILL 落空，不算被杀
        if (info.signaled && info.value == SIGKILL) info.reason = static_cast<ExitReason>(reason.load());
        MarkDead();
        {
            // 退出记录排在它之前的回调后面
            std::unique_lock lock(mu);
            cv.wait_for(lock, std::chrono::milliseconds(kDrainWaitMs), [&] { return events_drained && err_drained; });
            info.stderr_tail = OneLine(err_tail);
            exit_info = info;
            reaped = true;
            cv.notify_all();
        }
        HLOGI("worker %d exited signaled=%d value=%d reason=%d", info.pid, info.signaled, info.value,
              static_cast<int>(info.reason));
        listener->OnExit(info);
    }

    void Watchdog() {
        for (;;) {
            std::this_thread::sleep_for(std::chrono::milliseconds(250));
            const int64_t now = MonoMs();
            uint32_t ping = 0;
            {
                std::lock_guard lock(mu);
                if (exited) return;
            }
            if (page && __atomic_load_n(&page->crash_signal, __ATOMIC_ACQUIRE) != 0) {
                // 崩溃处理里加锁、分配内存，可能死锁在那里
                if (now - __atomic_load_n(&page->crash_time_ms, __ATOMIC_ACQUIRE) > opts.crash_hang_ms) {
                    HLOGW("worker %d stuck in crash handler (signal %d), killing", w.pid,
                          __atomic_load_n(&page->crash_signal, __ATOMIC_RELAXED));
                    KillWith(ExitReason::kCrashHang);
                }
                continue;
            }
            bool hang = false;
            {
                std::lock_guard lock(mu);
                // 冷启动 dlopen MaaCore 可能比心跳超时还久，握手有自己的超时
                if (dead || !ready) continue;
                if (ping_id != 0) {
                    if (now - ping_sent_ms <= opts.heartbeat_timeout_ms) continue;
                    hang = true;
                } else if (now - last_ping_ms >= opts.heartbeat_interval_ms) {
                    ping = ++next_id;
                } else {
                    continue;
                }
            }
            if (!hang) {
                // 发送锁可能只是被正常调用短暂占着，下一轮重试；一直拿不到才是卡在发送上
                std::unique_lock send_lock(send_mu, std::try_to_lock);
                const bool can_send = send_lock.owns_lock() && CtrlWritable();
                std::unique_lock lock(mu);
                if (can_send) {
                    ping_id = ping;
                    ping_sent_ms = last_ping_ms = now;
                    ping_blocked_ms = 0;
                    lock.unlock();
                    wproto::SendMessage(w.ctrl, wproto::kPing, 0, ping, 0, nullptr, 0, nullptr, 0);
                    continue;
                }
                if (ping_blocked_ms == 0) ping_blocked_ms = now;
                if (now - ping_blocked_ms <= opts.heartbeat_timeout_ms) continue;
            }
            HLOGW("worker %d heartbeat timeout, killing", w.pid);
            KillWith(ExitReason::kHang);
        }
    }

    void MarkReady() {
        std::lock_guard lock(mu);
        ready = true;
        last_ping_ms = MonoMs();
    }

    void AwaitExit(int timeout_ms) {
        std::unique_lock lock(mu);
        cv.wait_for(lock, std::chrono::milliseconds(timeout_ms), [&] { return exited; });
    }

    // 等到回收，带退出状态与 stderr
    bool AwaitReaped(int timeout_ms, ExitInfo *out) {
        std::unique_lock lock(mu);
        if (!cv.wait_for(lock, std::chrono::milliseconds(timeout_ms), [&] { return reaped; })) return false;
        *out = exit_info;
        return true;
    }
};

bool WorkerHost::Start(const std::string &lib_dir, Listener *listener, const HostOptions &opts, std::string *err,
                       ExitInfo *exit) {
    std::lock_guard start_lock(start_mu_);
    if (auto cur = Current()) {
        std::lock_guard s_lock(cur->mu);
        if (!cur->exited) {
            *err = "worker already running";
            return false;
        }
    }
    auto s = std::make_shared<Session>();
    s->listener = listener;
    s->opts = opts;

    const int page_fd = ASharedMemory_create("maameow_worker_status", wproto::kStatusPageSize);
    if (page_fd < 0) {
        *err = "ASharedMemory_create failed";
        return false;
    }
    void *page = mmap(nullptr, wproto::kStatusPageSize, PROT_READ | PROT_WRITE, MAP_SHARED, page_fd, 0);
    if (page == MAP_FAILED) {
        close(page_fd);
        *err = "mmap status page failed";
        return false;
    }
    s->page = static_cast<wproto::StatusPage *>(page);

    int err_pipe[2];
    if (pipe2(err_pipe, O_CLOEXEC) != 0) {
        *err = std::string("stderr pipe: ") + std::strerror(errno);
        close(page_fd);
        return false;
    }
    const bool spawned = SpawnWorker(lib_dir, err_pipe[1], &s->w, err);
    close(err_pipe[1]);
    if (!spawned) {
        close(err_pipe[0]);
        close(page_fd);
        return false;
    }
    s->err_fd = err_pipe[0];
    s->last_ping_ms = MonoMs();
    std::thread([s] { s->Waiter(); }).detach();
    std::thread([s] { s->StderrReader(); }).detach();
    std::thread([s] { s->CtrlReader(); }).detach();
    std::thread([s] { s->EventReader(); }).detach();
    std::thread([s] { s->BridgeServer(); }).detach();
    std::thread([s] { s->Watchdog(); }).detach();

    const Reply attach = s->Call(wproto::kAttachStatusPage, {}, {page_fd}, opts.ready_timeout_ms);
    close(page_fd);
    const Reply hello = attach.status == wproto::kOk
                        ? s->Call(wproto::kHello, {}, {}, opts.ready_timeout_ms) : attach;
    if (hello.status != wproto::kOk) {
        *err = "worker not ready, status=" + std::to_string(hello.status);
        // ctrl 断了多半是进程已经没了（自己退或被 LMK 杀），先等它落地，免得把别人的 SIGKILL 记成宿主杀的
        if (hello.status == wproto::kWorkerGone) s->AwaitExit(1000);
        s->KillWith(ExitReason::kKilled);
        ExitInfo ex;
        if (s->AwaitReaped(opts.crash_hang_ms + kDrainWaitMs, &ex)) {
            *err += (ex.signaled ? ", signal " : ", exit ") + std::to_string(ex.value);
            if (!ex.stderr_tail.empty()) *err += ", stderr: " + ex.stderr_tail;
            if (exit) *exit = std::move(ex);
        }
        return false;
    }
    s->MarkReady();
    {
        // 握手成功才发布，Pid() 不会把半启动或启动失败的进程当成可用
        std::lock_guard lock(mu_);
        session_ = s;
    }
    HLOGI("worker %d ready", s->w.pid);
    return true;
}

std::shared_ptr<Session> WorkerHost::Current() {
    std::lock_guard lock(mu_);
    return session_;
}

Reply WorkerHost::Call(uint8_t type, const std::vector<uint8_t> &payload, const std::vector<int> &fds,
                       int timeout_ms) {
    auto s = Current();
    return s ? s->Call(type, payload, fds, timeout_ms) : Reply{};
}

void WorkerHost::Post(uint8_t type, const std::vector<uint8_t> &payload) {
    if (auto s = Current()) s->Post(type, payload);
}

void WorkerHost::Shutdown(int grace_ms) {
    auto s = Current();
    if (!s) return;
    const auto deadline = std::chrono::steady_clock::now() + std::chrono::milliseconds(grace_ms);
    auto gone = [&] { return s->exited; };
    // 发送锁可能正被在途调用占着，grace 内反复尝试，不让健康的 worker 白等到被杀
    bool posted = false;
    for (;;) {
        if (!posted) posted = s->TryPost(wproto::kShutdown);
        const auto next = posted ? deadline : std::min(deadline, std::chrono::steady_clock::now() +
                                                                 std::chrono::milliseconds(50));
        std::unique_lock lock(s->mu);
        if (s->cv.wait_until(lock, next, gone)) return;
        if (std::chrono::steady_clock::now() >= deadline) break;
    }
    s->KillWith(ExitReason::kShutdown);
    // 等进程真退出：紧接着的 Start / Pid 不能把将死的旧 worker 当成活的
    s->AwaitExit(s->opts.crash_hang_ms);
}

void WorkerHost::Kill() {
    if (auto s = Current()) {
        s->KillWith(ExitReason::kKilled);
        s->AwaitExit(s->opts.crash_hang_ms);
    }
}

pid_t WorkerHost::Pid() {
    auto s = Current();
    if (!s) return -1;
    std::lock_guard lock(s->mu);
    return s->exited ? -1 : s->w.pid;
}

bool WorkerHost::Alive() { return Pid() > 0; }

} // namespace maameow::whost
