// worker 冒烟测试：扮演 RemoteService 拉起 libmaacore_worker 走一遍协议
// worker_smoke run|crash <lib_dir> <apk> <pak_off> <pak_len> <workdir>
// worker_smoke binding <lib_dir>    （需 LD_LIBRARY_PATH=<lib_dir>）
// worker_smoke host <lib_dir>        （WorkerHost：多路复用、退出归因、存活检测）

#include "worker_host.h"
#include "worker_spawn.h"
#include "worker_wire.h"

#include <atomic>
#include <cerrno>
#include <condition_variable>
#include <mutex>
#include <cstdio>
#include <cstdlib>
#include <cstring>
#include <dlfcn.h>
#include <elf.h>
#include <fcntl.h>
#include <link.h>
#include <poll.h>
#include <signal.h>
#include <string>
#include <sys/mman.h>
#include <sys/stat.h>
#include <sys/syscall.h>
#include <sys/wait.h>
#include <thread>
#include <unistd.h>

using namespace maameow;
using wproto::Message;
using wproto::Reader;
using wproto::Writer;

namespace {

int g_failures = 0;

#define EXPECT(cond, ...)                                  \
    do {                                                   \
        if (cond) {                                        \
            std::printf("[ OK ] " __VA_ARGS__);            \
        } else {                                           \
            std::printf("[FAIL] " __VA_ARGS__);            \
            ++g_failures;                                  \
        }                                                  \
        std::printf("\n");                                 \
    } while (0)

struct Host {
    whost::SpawnedWorker w;
    uint32_t seq = 0;
    std::atomic<int> events{0};
    std::atomic<int> bridge_calls{0};

    int32_t Call(uint8_t type, const Writer &req = {}, Message *resp = nullptr) {
        const uint32_t id = ++seq;
        if (!wproto::SendMessage(w.ctrl, type, 0, id, 0, req)) return wproto::kWorkerGone;
        for (;;) {
            Message m;
            if (wproto::RecvMessage(w.ctrl, &m) != wproto::RecvResult::kOk) return wproto::kWorkerGone;
            if (m.hdr.req_id != id) continue;
            const int32_t st = m.hdr.status;
            if (resp) *resp = std::move(m);
            return st;
        }
    }

    bool CallBool(uint8_t type, const Writer &req = {}) {
        Message m;
        if (Call(type, req, &m) != wproto::kOk) return false;
        Reader r(m.payload);
        return r.boolean() && r.done();
    }
};

void ServeEvents(Host *h) {
    for (;;) {
        Message m;
        if (wproto::RecvMessage(h->w.event, &m) != wproto::RecvResult::kOk) return;
        Reader r(m.payload);
        const int32_t msg = r.i32();
        const std::string json = r.str();
        if (h->events.fetch_add(1) < 3) std::printf("  event %d %.80s\n", msg, json.c_str());
    }
}

void ServeBridge(Host *h) {
    for (;;) {
        Message m;
        if (wproto::RecvMessage(h->w.bridge, &m) != wproto::RecvResult::kOk) return;
        h->bridge_calls.fetch_add(1);
        Writer w;
        if (m.hdr.type == wproto::kEnsureLatestFrame) w.boolean(false);
        wproto::SendMessage(h->w.bridge, m.hdr.type, wproto::kFlagResponse, m.hdr.req_id, wproto::kOk, w);
    }
}

std::string ReadAll(const std::string &path) {
    std::string out;
    FILE *f = std::fopen(path.c_str(), "rb");
    if (!f) return out;
    char buf[4096];
    size_t n;
    while ((n = std::fread(buf, 1, sizeof(buf), f)) > 0) out.append(buf, n);
    std::fclose(f);
    return out;
}

int32_t AddFd(Writer &w, int fd) {
    w.fds.push_back(fd);
    return static_cast<int32_t>(w.fds.size() - 1);
}

int OpenOut(const std::string &path, int flags) {
    return open(path.c_str(), flags | O_CREAT | O_CLOEXEC, 0600);
}

bool Mount(Host &h, const std::string &apk, uint64_t off, uint64_t len, const std::string &workdir) {
    const std::string out = workdir + "/out";
    mkdir(workdir.c_str(), 0771);
    mkdir(out.c_str(), 0771);
    Writer w;
    w.u32(0); // clear
    std::vector<wproto::MountEntry> e(7);
    e[0] = {wproto::kPack, 0, AddFd(w, open(apk.c_str(), O_RDONLY | O_CLOEXEC)), "/maa_vfs/base/resource", "", off, len};
    e[1] = {wproto::kLocal, 0, -1, "/maa_vfs/userdir", workdir + "/userdir", 0, 0};
    e[2] = {wproto::kFixed, wproto::kAsstSlot0, AddFd(w, OpenOut(out + "/asst.0.log", O_WRONLY | O_APPEND)),
            "/maa_vfs/userdir/debug/asst.log", "", 0, 0};
    e[3] = {wproto::kFixed, wproto::kAsstSlot1, AddFd(w, OpenOut(out + "/asst.1.log", O_WRONLY | O_APPEND)),
            "/maa_vfs/userdir/debug/asst.bak.log", "", 0, 0};
    e[4] = {wproto::kFixed, wproto::kAsstCtl, AddFd(w, OpenOut(out + "/asst.ctl", O_RDWR)),
            "/maa_vfs/userdir/debug/asst.ctl", "", 0, 0};
    e[5] = {wproto::kFixed, wproto::kCrashLog, AddFd(w, OpenOut(out + "/crash.log", O_WRONLY | O_APPEND)),
            "/maa_vfs/userdir/crash.log", "", 0, 0};
    e[6] = e[1]; // 重复的 LOCAL 覆盖同一挂载点
    w.u32(static_cast<uint32_t>(e.size()));
    for (auto &x: e) w.mount(x);
    Message resp;
    const int32_t st = h.Call(wproto::kMountLayers, w, &resp);
    for (int fd: w.fds) close(fd);
    if (st != wproto::kOk) std::printf("  MountLayers status=%d %s\n", st, Reader(resp.payload).str().c_str());
    return st == wproto::kOk;
}

int Run(const std::string &lib_dir, const std::string &apk, uint64_t off, uint64_t len,
        const std::string &workdir, bool crash) {
    Host h;
    std::string err;
    if (!whost::SpawnWorker(lib_dir, STDERR_FILENO, &h.w, &err)) {
        std::printf("spawn failed: %s\n", err.c_str());
        return 1;
    }
    std::thread(ServeEvents, &h).detach();
    std::thread(ServeBridge, &h).detach();

    Message hello;
    EXPECT(h.Call(wproto::kHello, {}, &hello) == wproto::kOk, "Hello");
    const int32_t pid = Reader(hello.payload).i32();
    EXPECT(pid == h.w.pid, "worker pid=%d", pid);

    // 状态页
    const int page_fd = static_cast<int>(syscall(__NR_memfd_create, "status", MFD_CLOEXEC));
    ftruncate(page_fd, wproto::kStatusPageSize);
    auto *page = static_cast<wproto::StatusPage *>(
            mmap(nullptr, wproto::kStatusPageSize, PROT_READ | PROT_WRITE, MAP_SHARED, page_fd, 0));
    Writer sp;
    sp.fd(page_fd);
    EXPECT(h.Call(wproto::kAttachStatusPage, sp) == wproto::kOk, "AttachStatusPage");
    close(page_fd);

    Message ver;
    EXPECT(h.Call(wproto::kGetVersion, {}, &ver) == wproto::kOk, "GetVersion = %s",
           Reader(ver.payload).str().c_str());
    EXPECT(h.Call(wproto::kLoadResource, Writer().str("/maa_vfs/base")) == wproto::kOrder,
           "LoadResource before SetUserDir rejected");
    EXPECT(Mount(h, apk, off, len, workdir), "MountLayers");
    EXPECT(h.CallBool(wproto::kSetUserDir, Writer().str("/maa_vfs/userdir")), "SetUserDir");
    EXPECT(h.CallBool(wproto::kLoadResource, Writer().str("/maa_vfs/base")), "LoadResource base");
    EXPECT(h.CallBool(wproto::kLoadResource, Writer().str("/maa_vfs/base/resource/global/YoStarEN")),
           "LoadResource global/YoStarEN");
    EXPECT(h.CallBool(wproto::kCreateInstance), "CreateInstance");
    EXPECT(h.CallBool(wproto::kHasInstance), "HasInstance");
    Message tasks;
    EXPECT(h.Call(wproto::kGetTasksList, {}, &tasks) == wproto::kOk, "GetTasksList");
    EXPECT(h.Call(wproto::kPing) == wproto::kOk, "Ping");

    const std::string asst = ReadAll(workdir + "/out/asst.0.log");
    EXPECT(asst.find("MaaCore Process Start") != std::string::npos, "asst.log written to FIXED slot (%zu bytes)",
           asst.size());
    struct stat st{};
    EXPECT(stat((workdir + "/userdir/debug").c_str(), &st) == 0 && S_ISDIR(st.st_mode),
           "userdir/debug created locally");
    EXPECT(stat((workdir + "/userdir/debug/asst.log").c_str(), &st) != 0, "asst.log not in local userdir");
    EXPECT(stat((workdir + "/userdir/cache/avatars").c_str(), &st) == 0, "cache/avatars created locally");

    int status = 0;
    if (crash) {
        kill(h.w.pid, SIGSEGV);
        waitpid(h.w.pid, &status, 0);
        EXPECT(WIFSIGNALED(status) && WTERMSIG(status) == SIGSEGV, "worker terminated by SIGSEGV (status=0x%x)",
               status);
        EXPECT(__atomic_load_n(&page->crash_signal, __ATOMIC_ACQUIRE) == SIGSEGV, "status page crash_signal=%d",
               page->crash_signal);
        const std::string crash_log = ReadAll(workdir + "/out/crash.log");
        EXPECT(crash_log.find("FATAL ERROR") != std::string::npos, "crash.log written (%zu bytes)",
               crash_log.size());
        const std::string after = ReadAll(workdir + "/out/asst.0.log");
        EXPECT(after.find("Signal caught") != std::string::npos, "asst.log has signal section");
    } else {
        EXPECT(h.Call(wproto::kDestroyInstance) == wproto::kOk, "DestroyInstance");
        close(h.w.lifeline); // 宿主退出：worker 读到 lifeline EOF 自行退出
        h.w.lifeline = -1;
        waitpid(h.w.pid, &status, 0);
        EXPECT(WIFEXITED(status) && WEXITSTATUS(status) == 0, "worker exited on lifeline EOF (status=0x%x)",
               status);
    }
    std::printf("events=%d bridge_calls=%d\n", h.events.load(), h.bridge_calls.load());
    whost::CloseWorkerFds(&h.w);
    return g_failures;
}

// libMaaCore 的 std::__ndk1 符号绑定到哪个库：读它的 JUMP_SLOT 重定位 GOT 槽，dladdr 回查
int Binding(const std::string &lib_dir) {
    void *worker = dlopen((lib_dir + "/libmaaworker.so").c_str(), RTLD_NOW | RTLD_LOCAL);
    void *core = dlopen((lib_dir + "/libMaaCore.so").c_str(), RTLD_NOW | RTLD_LOCAL);
    if (!worker || !core) {
        std::printf("dlopen failed: %s\n", dlerror());
        return 1;
    }
    struct Ctx {
        int total = 0;
        int utils = 0;
        int self = 0;
        int cxx_shared = 0;
        std::string sample;
    } ctx;
    dl_iterate_phdr([](dl_phdr_info *info, size_t, void *p) -> int {
        auto *c = static_cast<Ctx *>(p);
        if (!info->dlpi_name || !std::strstr(info->dlpi_name, "libMaaCore.so")) return 0;
        const ElfW(Dyn) *dyn = nullptr;
        for (int i = 0; i < info->dlpi_phnum; ++i) {
            if (info->dlpi_phdr[i].p_type == PT_DYNAMIC) {
                dyn = reinterpret_cast<const ElfW(Dyn) *>(info->dlpi_addr + info->dlpi_phdr[i].p_vaddr);
            }
        }
        const ElfW(Sym) *symtab = nullptr;
        const char *strtab = nullptr;
        const ElfW(Rela) *jmprel = nullptr;
        size_t relsz = 0;
        for (; dyn && dyn->d_tag != DT_NULL; ++dyn) {
            // bionic 不改写 .dynamic，d_ptr 是未加基址的虚拟地址
            const uintptr_t ptr = info->dlpi_addr + dyn->d_un.d_ptr;
            if (dyn->d_tag == DT_SYMTAB) symtab = reinterpret_cast<const ElfW(Sym) *>(ptr);
            if (dyn->d_tag == DT_STRTAB) strtab = reinterpret_cast<const char *>(ptr);
            if (dyn->d_tag == DT_JMPREL) jmprel = reinterpret_cast<const ElfW(Rela) *>(ptr);
            if (dyn->d_tag == DT_PLTRELSZ) relsz = dyn->d_un.d_val;
        }
        if (!symtab || !strtab || !jmprel) return 1;
        for (size_t i = 0; i < relsz / sizeof(ElfW(Rela)); ++i) {
            const char *name = strtab + symtab[ELF64_R_SYM(jmprel[i].r_info)].st_name;
            if (std::strncmp(name, "_ZNSt6__ndk1", 12) != 0) continue;
            void *target = *reinterpret_cast<void **>(info->dlpi_addr + jmprel[i].r_offset);
            Dl_info di{};
            if (!dladdr(target, &di) || !di.dli_fname) continue;
            ++c->total;
            if (std::strstr(di.dli_fname, "libMaaUtils.so")) ++c->utils;
            else if (std::strstr(di.dli_fname, "libMaaCore.so")) ++c->self;
            else if (std::strstr(di.dli_fname, "libc++_shared.so")) {
                ++c->cxx_shared;
                if (c->sample.empty()) c->sample = name;
            }
        }
        return 1;
    }, &ctx);
    // 本地组按广度优先：libMaaCore 自身导出的模板实例优先，其余落到 libMaaUtils；不能有落到 libc++_shared 的
    EXPECT(ctx.total > 0 && ctx.cxx_shared == 0 && ctx.utils + ctx.self == ctx.total,
           "libMaaCore std::__ndk1 PLT: %d total, %d libMaaUtils, %d self, %d libc++_shared %s",
           ctx.total, ctx.utils, ctx.self, ctx.cxx_shared, ctx.sample.c_str());
    return g_failures;
}


struct TestListener : whost::Listener {
    std::mutex mu;
    std::condition_variable cv;
    std::vector<whost::ExitInfo> exits;
    std::atomic<int> events{0};

    void OnEvent(int32_t, std::string_view) override { events.fetch_add(1); }

    int32_t OnBridge(uint8_t, Reader &, Writer *) override { return wproto::kOk; }

    void OnExit(const whost::ExitInfo &info) override {
        std::lock_guard lock(mu);
        exits.push_back(info);
        cv.notify_all();
    }

    bool WaitExit(size_t n, whost::ExitInfo *out, int ms = 10000) {
        std::unique_lock lock(mu);
        if (!cv.wait_for(lock, std::chrono::milliseconds(ms), [&] { return exits.size() >= n; })) return false;
        *out = exits[n - 1];
        return true;
    }
};

std::vector<uint8_t> Bytes(const Writer &w) { return w.buf; }

std::string VersionOf(whost::WorkerHost &host) {
    const whost::Reply r = host.Call(wproto::kGetVersion, {}, {}, 5000);
    if (r.status != wproto::kOk) return "status=" + std::to_string(r.status);
    return Reader(r.payload).str();
}

int Host(const std::string &lib_dir) {
    whost::WorkerHost host;
    TestListener l;
    whost::HostOptions opts;
    opts.heartbeat_interval_ms = 300;
    opts.heartbeat_timeout_ms = 1500;
    std::string err;
    whost::ExitInfo ex;

    // 验证 worker main 关闭了宿主非 CLOEXEC 继承来的多余 fd
    int leaked_pipe[2] = {-1, -1};
    int leaked_wr = -1;
    if (pipe2(leaked_pipe, O_CLOEXEC) == 0) {
        leaked_wr = fcntl(leaked_pipe[1], F_DUPFD, 16);
        close(leaked_pipe[1]);
        leaked_pipe[1] = -1;
    }
    EXPECT(leaked_pipe[0] >= 0 && leaked_wr >= 16, "prepared inherited non-CLOEXEC fd=%d", leaked_wr);
    EXPECT(host.Start(lib_dir, &l, opts, &err), "Start %s", err.c_str());
    if (leaked_wr >= 0) {
        close(leaked_wr);
        leaked_wr = -1;
    }
    if (leaked_pipe[0] >= 0) {
        pollfd pfd{leaked_pipe[0], POLLIN, 0};
        char dummy = 0;
        const int pr = poll(&pfd, 1, 500);
        const ssize_t nr = pr > 0 ? read(leaked_pipe[0], &dummy, 1) : -1;
        EXPECT(pr > 0 && nr == 0, "worker closed inherited extra fd (poll=%d revents=0x%x read=%zd)",
               pr, pfd.revents, nr);
        close(leaked_pipe[0]);
        leaked_pipe[0] = -1;
    }
    EXPECT(!host.Start(lib_dir, &l, opts, &err), "second Start rejected");
    const std::string ver = VersionOf(host);
    EXPECT(ver.rfind('v', 0) == 0, "GetVersion via host = %s", ver.c_str());

    std::atomic<int> ok{0};
    std::vector<std::thread> ts;
    for (int i = 0; i < 8; ++i) {
        ts.emplace_back([&] {
            for (int k = 0; k < 20; ++k) {
                if (host.Call(k % 2 ? wproto::kPing : wproto::kGetVersion, {}, {}, 5000).status == wproto::kOk) ++ok;
            }
        });
    }
    for (auto &t: ts) t.join();
    EXPECT(ok.load() == 160, "160 concurrent calls multiplexed (%d ok)", ok.load());
    EXPECT(host.Call(wproto::kLoadResource, Bytes(Writer().str("/maa_vfs/base")), {}, 5000).status == wproto::kOrder,
           "order enforced through host");
    std::this_thread::sleep_for(std::chrono::milliseconds(1200));
    EXPECT(host.Alive(), "heartbeat keeps healthy worker alive");

    // 挂起中的调用在 worker 死亡时立即失败
    const pid_t pid1 = host.Pid();
    kill(pid1, SIGSTOP);
    std::atomic<int32_t> pending_status{1};
    std::thread waiter([&] { pending_status = host.Call(wproto::kGetVersion, {}, {}, 0).status; });
    std::this_thread::sleep_for(std::chrono::milliseconds(200));
    host.Kill();
    waiter.join();
    EXPECT(pending_status.load() == wproto::kWorkerGone, "pending call failed on death (%d)", pending_status.load());
    EXPECT(l.WaitExit(1, &ex) && ex.pid == pid1 && ex.signaled && ex.value == SIGKILL &&
           ex.reason == whost::ExitReason::kKilled, "exit: killed (sig=%d reason=%d)", ex.value, (int) ex.reason);
    EXPECT(host.Call(wproto::kPing, {}, {}, 1000).status == wproto::kWorkerGone, "call after death fails fast");

    // 整体卡死：心跳超时被 SIGKILL
    EXPECT(host.Start(lib_dir, &l, opts, &err), "restart %s", err.c_str());
    const pid_t pid2 = host.Pid();
    EXPECT(pid2 > 0 && pid2 != pid1, "new pid %d", pid2);
    kill(pid2, SIGSTOP);
    EXPECT(l.WaitExit(2, &ex) && ex.pid == pid2 && ex.reason == whost::ExitReason::kHang,
           "exit: hang detected (reason=%d)", (int) ex.reason);

    // 崩溃：MaaCore 处理后重抛，原样上报信号
    EXPECT(host.Start(lib_dir, &l, opts, &err), "restart %s", err.c_str());
    const pid_t pid3 = host.Pid();
    host.Call(wproto::kSetUserDir, Bytes(Writer().str("/data/local/tmp/maameow_native_tests/host_userdir")), {}, 5000);
    kill(pid3, SIGSEGV);
    EXPECT(l.WaitExit(3, &ex) && ex.pid == pid3 && ex.signaled && ex.value == SIGSEGV &&
           ex.reason == whost::ExitReason::kNone, "exit: SIGSEGV rethrown (sig=%d reason=%d)", ex.value,
           (int) ex.reason);

    // 关停超时被杀：返回时进程已退出，紧接着的 Start 拿到的是新 worker
    EXPECT(host.Start(lib_dir, &l, opts, &err), "restart %s", err.c_str());
    const pid_t pid4 = host.Pid();
    kill(pid4, SIGSTOP);
    host.Shutdown(300);
    EXPECT(host.Pid() == -1, "shutdown returns after SIGKILLed worker exited (pid=%d)", host.Pid());
    EXPECT(l.WaitExit(4, &ex) && ex.pid == pid4 && ex.reason == whost::ExitReason::kShutdown,
           "exit: shutdown timeout killed (reason=%d)", (int) ex.reason);

    // 正常退出
    EXPECT(host.Start(lib_dir, &l, opts, &err), "restart %s", err.c_str());
    const pid_t pid5 = host.Pid();
    EXPECT(pid5 > 0 && pid5 != pid4, "fresh worker after killed shutdown (%d)", pid5);
    host.Shutdown(3000);
    EXPECT(l.WaitExit(5, &ex) && ex.pid == pid5 && !ex.signaled && ex.value == 0, "exit: shutdown code=%d",
           ex.value);
    EXPECT(!host.Alive(), "not alive after shutdown");

    // 起不来：只有 worker 可执行文件的目录里 dlopen libmaaworker 失败，退出码与 stderr 带进启动失败详情
    const std::string bad_dir = "/data/local/tmp/maameow_native_tests/launch_fail";
    mkdir(bad_dir.c_str(), 0700);
    const std::string bad_exe = bad_dir + "/libmaacore_worker.so";
    unlink(bad_exe.c_str());
    symlink((lib_dir + "/libmaacore_worker.so").c_str(), bad_exe.c_str());
    whost::ExitInfo fail;
    EXPECT(!host.Start(bad_dir, &l, opts, &err, &fail), "start without libmaaworker fails");
    EXPECT(fail.pid > 0 && !fail.signaled && fail.value == wproto::kExitLaunchFailed &&
           fail.reason == whost::ExitReason::kNone, "launch failure exit=%d reason=%d", fail.value, (int) fail.reason);
    EXPECT(fail.stderr_tail.find("dlopen libmaaworker") != std::string::npos, "stderr captured: %s",
           fail.stderr_tail.c_str());
    EXPECT(err.find("exit 90") != std::string::npos && err.find("dlopen libmaaworker") != std::string::npos &&
           err.find("step=attach_status") != std::string::npos && err.find("stage=dlopen_worker") != std::string::npos,
           "start error detail: %s", err.c_str());
    EXPECT(l.WaitExit(6, &ex) && ex.pid == fail.pid && ex.stderr_tail == fail.stderr_tail, "exit record carries stderr");
    EXPECT(!host.Alive(), "no worker after failed start");
    return g_failures;
}

} // namespace

int main(int argc, char **argv) {
    signal(SIGPIPE, SIG_IGN);
    setvbuf(stdout, nullptr, _IONBF, 0);
    const std::string mode = argc > 1 ? argv[1] : "";
    if (mode == "binding" && argc == 3) return Binding(argv[2]);
    if (mode == "host" && argc == 3) return Host(argv[2]);
    if ((mode == "run" || mode == "crash") && argc == 7) {
        return Run(argv[2], argv[3], std::strtoull(argv[4], nullptr, 10), std::strtoull(argv[5], nullptr, 10),
                   argv[6], mode == "crash");
    }
    std::printf("usage: worker_smoke run|crash <lib_dir> <apk> <pak_off> <pak_len> <workdir>\n"
                "       worker_smoke binding <lib_dir>\n");
    return 2;
}
