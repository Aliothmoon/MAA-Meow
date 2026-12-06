#include "crash_guard.h"

#include "worker_proto.h"

#include <atomic>
#include <cstring>
#include <ctime>
#include <link.h>
#include <mutex>
#include <pthread.h>
#include <sys/syscall.h>
#include <ucontext.h>
#include <unistd.h>

namespace maameow::crash {

namespace {

constexpr int kMaxSig = 32;
// 宿主在崩溃处理开始 3 秒后判卡死；交给 debuggerd 后再多给这么久
constexpr int64_t kDebuggerdGraceMs = 7000;

struct sigaction g_orig[kMaxSig];
std::atomic<bool> g_saved[kMaxSig];
std::atomic<sighandler_t> g_maacore[kMaxSig];
std::atomic<int> g_crash_sig{0};
std::atomic<pid_t> g_crash_tid{0}; // 现场写好后才发布
std::atomic<wproto::StatusPage *> g_page{nullptr};
siginfo_t g_info;
void *g_uctx = nullptr;
std::mutex g_install_mu;

// libbytehook / libshadowhook 的代码段：它们读内存时自带 siglongjmp 保护，故障要先交回原处理
struct Range {
    uintptr_t begin, end;
};
Range g_hook_ranges[4];
std::atomic<int> g_hook_range_count{0};

bool Managed(int sig) {
    return sig == SIGSEGV || sig == SIGABRT || sig == SIGFPE || sig == SIGILL || sig == SIGBUS;
}

uintptr_t PcOf(void *uctx) {
    if (!uctx) return 0;
    auto *uc = static_cast<ucontext_t *>(uctx);
#if defined(__aarch64__)
    return static_cast<uintptr_t>(uc->uc_mcontext.pc);
#elif defined(__x86_64__)
    return static_cast<uintptr_t>(uc->uc_mcontext.gregs[REG_RIP]);
#else
    return 0;
#endif
}

bool InHookLibs(uintptr_t pc) {
    const int n = g_hook_range_count.load(std::memory_order_acquire);
    for (int i = 0; i < n; ++i) {
        if (pc >= g_hook_ranges[i].begin && pc < g_hook_ranges[i].end) return true;
    }
    return false;
}

int CollectHookLib(dl_phdr_info *info, size_t, void *) {
    const char *name = info->dlpi_name;
    if (!name) return 0;
    const char *base = std::strrchr(name, '/');
    base = base ? base + 1 : name;
    if (std::strcmp(base, "libbytehook.so") != 0 && std::strcmp(base, "libshadowhook.so") != 0) return 0;
    for (int i = 0; i < info->dlpi_phnum; ++i) {
        const auto &ph = info->dlpi_phdr[i];
        if (ph.p_type != PT_LOAD || !(ph.p_flags & PF_X)) continue;
        const int n = g_hook_range_count.load(std::memory_order_relaxed);
        if (n >= 4) return 1;
        g_hook_ranges[n] = {info->dlpi_addr + ph.p_vaddr, info->dlpi_addr + ph.p_vaddr + ph.p_memsz};
        g_hook_range_count.store(n + 1, std::memory_order_release);
    }
    return 0;
}

int64_t MonoMs() {
    timespec ts{};
    clock_gettime(CLOCK_MONOTONIC, &ts);
    return ts.tv_sec * 1000 + ts.tv_nsec / 1000000;
}

void CallOrig(int sig, siginfo_t *info, void *uctx) {
    const struct sigaction &o = g_orig[sig];
    if (o.sa_flags & SA_SIGINFO) {
        if (o.sa_sigaction) o.sa_sigaction(sig, info, uctx);
    } else if (o.sa_handler != SIG_DFL && o.sa_handler != SIG_IGN && o.sa_handler) {
        o.sa_handler(sig);
    }
}

[[noreturn]] void Rethrow(int sig, siginfo_t *info, void *uctx) {
    if (sig > 0 && sig < kMaxSig && g_saved[sig].load(std::memory_order_acquire)) {
        sigaction(sig, &g_orig[sig], nullptr);
        // debuggerd 要 ptrace 全部线程逐个回溯再写 tombstone，线程多又被抢 CPU 时宿主的卡死时限不够用，把起点后移
        if (auto *p = g_page.load(std::memory_order_acquire)) {
            __atomic_store_n(&p->crash_time_ms, MonoMs() + kDebuggerdGraceMs, __ATOMIC_RELEASE);
        }
        // 以原始 siginfo / ucontext 链式调用 debuggerd，tombstone 保留真实故障现场
        CallOrig(sig, info, uctx);
    }
    signal(sig, SIG_DFL);
    // 内核进处理函数时已屏蔽该信号，不解除的话 raise 只会挂起
    sigset_t set;
    sigemptyset(&set);
    sigaddset(&set, sig);
    pthread_sigmask(SIG_UNBLOCK, &set, nullptr);
    raise(sig);
    syscall(SYS_exit_group, 128 + sig);
    __builtin_unreachable();
}

void Wrapper(int sig, siginfo_t *info, void *uctx) {
    if (InHookLibs(PcOf(uctx))) {
        CallOrig(sig, info, uctx);
        return;
    }
    int expected = 0;
    if (!g_crash_sig.compare_exchange_strong(expected, sig)) {
        // 已有线程在崩溃处理中，MaaCore 的处理函数不可重入
        Rethrow(sig, info, uctx);
    }
    if (info) g_info = *info;
    g_uctx = uctx;
    g_crash_tid.store(gettid(), std::memory_order_release);
    if (auto *p = g_page.load(std::memory_order_acquire)) {
        __atomic_store_n(&p->crash_time_ms, MonoMs(), __ATOMIC_RELAXED);
        __atomic_store_n(&p->crash_signal, sig, __ATOMIC_RELEASE);
    }
    const sighandler_t h = g_maacore[sig].load(std::memory_order_acquire);
    if (h && h != SIG_DFL && h != SIG_IGN) h(sig);
    Rethrow(sig, info ? &g_info : nullptr, uctx);
}

} // namespace

void Init() {
    if (g_hook_range_count.load(std::memory_order_acquire) == 0) {
        dl_iterate_phdr(CollectHookLib, nullptr);
    }
}

void AttachStatusPage(void *page) {
    auto *p = static_cast<wproto::StatusPage *>(page);
    if (p) {
        p->magic = wproto::kStatusMagic;
        p->version = 1;
    }
    g_page.store(p, std::memory_order_release);
}

bool OnSignal(int sig, sighandler_t handler, sighandler_t *prev) {
    if (!Managed(sig) || handler == SIG_DFL || handler == SIG_IGN || handler == SIG_ERR) return false;
    // 并发首次安装时后来者会把已装上的 Wrapper 当原处理存下，崩溃时自己调自己
    std::lock_guard lock(g_install_mu);
    if (!g_saved[sig].load(std::memory_order_acquire)) {
        // 存完整 sigaction：debuggerd 是带 SA_SIGINFO | SA_ONSTACK 的三参数处理
        sigaction(sig, nullptr, &g_orig[sig]);
        g_saved[sig].store(true, std::memory_order_release);
    }
    const sighandler_t old = g_maacore[sig].exchange(handler, std::memory_order_acq_rel);
    struct sigaction sa{};
    sa.sa_sigaction = Wrapper;
    sa.sa_flags = SA_SIGINFO | SA_ONSTACK | SA_RESTART;
    sigemptyset(&sa.sa_mask);
    if (sigaction(sig, &sa, nullptr) != 0) {
        *prev = SIG_ERR;
        return true;
    }
    if (old) *prev = old;
    else *prev = (g_orig[sig].sa_flags & SA_SIGINFO) ? SIG_DFL : g_orig[sig].sa_handler;
    return true;
}

void OnExit() {
    // 别的线程此时退出不能拿崩溃线程的现场重抛
    if (g_crash_tid.load(std::memory_order_acquire) != gettid()) return;
    const int sig = g_crash_sig.load(std::memory_order_acquire);
    if (sig != 0) Rethrow(sig, &g_info, g_uctx);
}

} // namespace maameow::crash
