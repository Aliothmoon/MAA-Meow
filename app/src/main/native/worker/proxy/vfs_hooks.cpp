#include "vfs_hooks.h"

#include "crash_guard.h"
#include "worker_proto.h"
#include "vfs_fd.h"
#include "vfs_ops.h"
#include "vfs_table.h"

#include <android/log.h>
#include <atomic>
#include <bytehook.h>
#include <cerrno>
#include <cstdarg>
#include <cstring>
#include <dlfcn.h>
#include <fcntl.h>
#include <sys/mman.h>
#include <sys/sendfile.h>
#include <unistd.h>

#define LOG_TAG "MaaWorkerVfs"

namespace maameow::vfs {

namespace {

// 只拦 MaaCore 依赖链；本库、ART、系统库都不碰
bool IsTargetCaller(const char *caller_path, void *) {
    if (!caller_path) return false;
    const char *base = std::strrchr(caller_path, '/');
    base = base ? base + 1 : caller_path;
    return std::strcmp(base, "libMaaCore.so") == 0 ||
           std::strcmp(base, "libMaaUtils.so") == 0 ||
           std::strcmp(base, "libonnxruntime.so") == 0 ||
           std::strcmp(base, "libopencv_world4.so") == 0 ||
           std::strcmp(base, "libc++_shared.so") == 0;
}

bool OpenNeedsMode(int flags) {
    return (flags & O_CREAT) != 0 || (flags & O_TMPFILE) == O_TMPFILE;
}

template<typename T>
T Fail(int err, T ret) {
    errno = err;
    return ret;
}

// ── 路径类 ──

int HookStat(const char *path, struct stat *st) {
    BYTEHOOK_STACK_SCOPE();
    if (!IsVfsPath(path)) return BYTEHOOK_CALL_PREV(HookStat, path, st);
    return ops::Stat(path, st, false);
}

int HookLstat(const char *path, struct stat *st) {
    BYTEHOOK_STACK_SCOPE();
    if (!IsVfsPath(path)) return BYTEHOOK_CALL_PREV(HookLstat, path, st);
    return ops::Stat(path, st, true);
}

int HookFstatat(int dirfd, const char *path, struct stat *st, int flags) {
    BYTEHOOK_STACK_SCOPE();
    if (!IsVfsPath(path)) return BYTEHOOK_CALL_PREV(HookFstatat, dirfd, path, st, flags);
    return ops::Stat(path, st, flags & AT_SYMLINK_NOFOLLOW);
}

int HookAccess(const char *path, int mode) {
    BYTEHOOK_STACK_SCOPE();
    if (!IsVfsPath(path)) return BYTEHOOK_CALL_PREV(HookAccess, path, mode);
    return ops::Access(path, mode);
}

int HookFaccessat(int dirfd, const char *path, int mode, int flags) {
    BYTEHOOK_STACK_SCOPE();
    if (!IsVfsPath(path)) return BYTEHOOK_CALL_PREV(HookFaccessat, dirfd, path, mode, flags);
    return ops::Access(path, mode);
}

char *HookRealpath(const char *path, char *resolved) {
    BYTEHOOK_STACK_SCOPE();
    if (!IsVfsPath(path)) return BYTEHOOK_CALL_PREV(HookRealpath, path, resolved);
    return ops::Realpath(path, resolved);
}

ssize_t HookReadlink(const char *path, char *buf, size_t size) {
    BYTEHOOK_STACK_SCOPE();
    if (!IsVfsPath(path)) return BYTEHOOK_CALL_PREV(HookReadlink, path, buf, size);
    return ops::Readlink(path, buf, size);
}

DIR *HookOpendir(const char *path) {
    BYTEHOOK_STACK_SCOPE();
    if (!IsVfsPath(path)) return BYTEHOOK_CALL_PREV(HookOpendir, path);
    return ops::Opendir(path);
}

FILE *HookFopen(const char *path, const char *mode) {
    BYTEHOOK_STACK_SCOPE();
    if (!IsVfsPath(path)) return BYTEHOOK_CALL_PREV(HookFopen, path, mode);
    return ops::Fopen(path, mode);
}

int HookOpen(const char *path, int flags, ...) {
    BYTEHOOK_STACK_SCOPE();
    mode_t mode = 0;
    if (OpenNeedsMode(flags)) {
        va_list ap;
        va_start(ap, flags);
        mode = static_cast<mode_t>(va_arg(ap, int));
        va_end(ap);
    }
    if (!IsVfsPath(path)) {
        auto prev = reinterpret_cast<int (*)(const char *, int, ...)>(
                bytehook_get_prev_func(reinterpret_cast<void *>(&HookOpen)));
        return OpenNeedsMode(flags) ? prev(path, flags, mode) : prev(path, flags);
    }
    return ops::Open(path, flags, mode);
}

int HookOpen2(const char *path, int flags) {
    BYTEHOOK_STACK_SCOPE();
    if (!IsVfsPath(path)) return BYTEHOOK_CALL_PREV(HookOpen2, path, flags);
    return ops::Open(path, flags, 0);
}

int HookOpenat(int dirfd, const char *path, int flags, ...) {
    BYTEHOOK_STACK_SCOPE();
    mode_t mode = 0;
    if (OpenNeedsMode(flags)) {
        va_list ap;
        va_start(ap, flags);
        mode = static_cast<mode_t>(va_arg(ap, int));
        va_end(ap);
    }
    if (!IsVfsPath(path)) {
        auto prev = reinterpret_cast<int (*)(int, const char *, int, ...)>(
                bytehook_get_prev_func(reinterpret_cast<void *>(&HookOpenat)));
        return OpenNeedsMode(flags) ? prev(dirfd, path, flags, mode) : prev(dirfd, path, flags);
    }
    return ops::Open(path, flags, mode);
}

int HookOpenat2(int dirfd, const char *path, int flags) {
    BYTEHOOK_STACK_SCOPE();
    if (!IsVfsPath(path)) return BYTEHOOK_CALL_PREV(HookOpenat2, dirfd, path, flags);
    return ops::Open(path, flags, 0);
}

int HookMkdir(const char *path, mode_t mode) {
    BYTEHOOK_STACK_SCOPE();
    if (!IsVfsPath(path)) return BYTEHOOK_CALL_PREV(HookMkdir, path, mode);
    return ops::Mkdir(path, mode);
}

int HookRename(const char *from, const char *to) {
    BYTEHOOK_STACK_SCOPE();
    if (!IsVfsPath(from) && !IsVfsPath(to)) return BYTEHOOK_CALL_PREV(HookRename, from, to);
    return ops::Rename(from, to);
}

int HookRemove(const char *path) {
    BYTEHOOK_STACK_SCOPE();
    if (!IsVfsPath(path)) return BYTEHOOK_CALL_PREV(HookRemove, path);
    return ops::Remove(path);
}

int HookUnlink(const char *path) {
    BYTEHOOK_STACK_SCOPE();
    if (!IsVfsPath(path)) return BYTEHOOK_CALL_PREV(HookUnlink, path);
    return ops::Unlink(path);
}

int HookRmdir(const char *path) {
    BYTEHOOK_STACK_SCOPE();
    if (!IsVfsPath(path)) return BYTEHOOK_CALL_PREV(HookRmdir, path);
    return ops::Rmdir(path);
}

int HookUnlinkat(int dirfd, const char *path, int flags) {
    BYTEHOOK_STACK_SCOPE();
    if (!IsVfsPath(path)) return BYTEHOOK_CALL_PREV(HookUnlinkat, dirfd, path, flags);
    return ops::Unlinkat(path, flags);
}

int HookTruncate(const char *path, off_t length) {
    BYTEHOOK_STACK_SCOPE();
    if (!IsVfsPath(path)) return BYTEHOOK_CALL_PREV(HookTruncate, path, length);
    return ops::Truncate(path, length);
}

int HookUtimensat(int dirfd, const char *path, const struct timespec times[2], int flags) {
    BYTEHOOK_STACK_SCOPE();
    if (!IsVfsPath(path)) return BYTEHOOK_CALL_PREV(HookUtimensat, dirfd, path, times, flags);
    return ops::Utimensat(path, times, flags);
}

int HookFchmodat(int dirfd, const char *path, mode_t mode, int flags) {
    BYTEHOOK_STACK_SCOPE();
    if (!IsVfsPath(path)) return BYTEHOOK_CALL_PREV(HookFchmodat, dirfd, path, mode, flags);
    return ops::Fchmodat(path, mode, flags);
}

int HookStatvfs(const char *path, struct statvfs *buf) {
    BYTEHOOK_STACK_SCOPE();
    if (!IsVfsPath(path)) return BYTEHOOK_CALL_PREV(HookStatvfs, path, buf);
    return ops::Statvfs(path, buf);
}

long HookPathconf(const char *path, int name) {
    BYTEHOOK_STACK_SCOPE();
    if (!IsVfsPath(path)) return BYTEHOOK_CALL_PREV(HookPathconf, path, name);
    return ops::Pathconf(path, name);
}

int HookSymlink(const char *target, const char *linkpath) {
    BYTEHOOK_STACK_SCOPE();
    if (!IsVfsPath(linkpath)) return BYTEHOOK_CALL_PREV(HookSymlink, target, linkpath);
    return ops::Symlink(target, linkpath);
}

int HookLink(const char *from, const char *to) {
    BYTEHOOK_STACK_SCOPE();
    if (!IsVfsPath(from) && !IsVfsPath(to)) return BYTEHOOK_CALL_PREV(HookLink, from, to);
    return ops::Link(from, to);
}

// ── fd 类 ──

DIR *HookFdopendir(int fd) {
    BYTEHOOK_STACK_SCOPE();
    auto st = LookupVfd(fd);
    if (!st) return BYTEHOOK_CALL_PREV(HookFdopendir, fd);
    if (st->kind != VfdKind::kDir) return Fail<DIR *>(ENOTDIR, nullptr);
    // fdopendir 接管 fd 但要留到 closedir：remove_all 还会拿它做 unlinkat/openat 的 dirfd，提前关掉号码会被别的线程复用
    return OpenVirtualDir(st->dir_items, fd);
}

struct dirent *HookReaddir(DIR *dir) {
    BYTEHOOK_STACK_SCOPE();
    if (!IsVirtualDir(dir)) return BYTEHOOK_CALL_PREV(HookReaddir, dir);
    return ReadVirtualDir(dir);
}

int HookClosedir(DIR *dir) {
    BYTEHOOK_STACK_SCOPE();
    if (CloseVirtualDir(dir)) return 0;
    return BYTEHOOK_CALL_PREV(HookClosedir, dir);
}

FILE *HookFdopen(int fd, const char *mode) {
    BYTEHOOK_STACK_SCOPE();
    auto st = LookupVfd(fd);
    if (!st) return BYTEHOOK_CALL_PREV(HookFdopen, fd, mode);
    if (!mode) return Fail<FILE *>(EINVAL, nullptr);
    if (std::strpbrk(mode, "wa+")) return Fail<FILE *>(EROFS, nullptr);
    if (st->kind == VfdKind::kDir) return Fail<FILE *>(EISDIR, nullptr);
    return FdopenVfd(fd, std::move(st));
}

ssize_t HookRead(int fd, void *buf, size_t count) {
    BYTEHOOK_STACK_SCOPE();
    auto st = LookupVfd(fd);
    if (!st) return BYTEHOOK_CALL_PREV(HookRead, fd, buf, count);
    return VfdRead(*st, buf, count);
}

ssize_t HookReadChk(int fd, void *buf, size_t count, size_t buf_size) {
    BYTEHOOK_STACK_SCOPE();
    auto st = LookupVfd(fd);
    if (!st) return BYTEHOOK_CALL_PREV(HookReadChk, fd, buf, count, buf_size);
    if (count > buf_size) abort();
    return VfdRead(*st, buf, count);
}

ssize_t HookPread(int fd, void *buf, size_t count, off64_t offset) {
    BYTEHOOK_STACK_SCOPE();
    auto st = LookupVfd(fd);
    if (!st) return BYTEHOOK_CALL_PREV(HookPread, fd, buf, count, offset);
    return VfdPread(*st, buf, count, offset);
}

off64_t HookLseek(int fd, off64_t offset, int whence) {
    BYTEHOOK_STACK_SCOPE();
    auto st = LookupVfd(fd);
    if (!st) return BYTEHOOK_CALL_PREV(HookLseek, fd, offset, whence);
    return VfdLseek(*st, offset, whence);
}

int HookFstat(int fd, struct stat *out) {
    BYTEHOOK_STACK_SCOPE();
    auto st = LookupVfd(fd);
    if (!st) return BYTEHOOK_CALL_PREV(HookFstat, fd, out);
    VfdFstat(*st, out);
    return 0;
}

void *HookMmap(void *addr, size_t length, int prot, int flags, int fd, off64_t offset) {
    BYTEHOOK_STACK_SCOPE();
    auto st = LookupVfd(fd);
    if (!st) return BYTEHOOK_CALL_PREV(HookMmap, addr, length, prot, flags, fd, offset);
    return VfdMmap(*st, addr, length, prot, flags, offset);
}

int HookMunmap(void *addr, size_t length) {
    BYTEHOOK_STACK_SCOPE();
    int rc = 0;
    if (UnmapFixup(addr, &rc)) return rc;
    return BYTEHOOK_CALL_PREV(HookMunmap, addr, length);
}

int HookClose(int fd) {
    BYTEHOOK_STACK_SCOPE();
    UnregisterVfd(fd);
    return BYTEHOOK_CALL_PREV(HookClose, fd);
}

int HookDup(int oldfd) {
    BYTEHOOK_STACK_SCOPE();
    const int fd = BYTEHOOK_CALL_PREV(HookDup, oldfd);
    if (fd >= 0) {
        if (auto st = LookupVfd(oldfd)) RegisterVfd(fd, std::move(st));
    }
    return fd;
}

int HookDup2(int oldfd, int newfd) {
    BYTEHOOK_STACK_SCOPE();
    auto st = LookupVfd(oldfd);
    const int fd = BYTEHOOK_CALL_PREV(HookDup2, oldfd, newfd);
    if (fd >= 0 && oldfd != newfd) {
        if (st) RegisterVfd(fd, std::move(st));
        else UnregisterVfd(fd);
    }
    return fd;
}

int HookDup3(int oldfd, int newfd, int flags) {
    BYTEHOOK_STACK_SCOPE();
    auto st = LookupVfd(oldfd);
    const int fd = BYTEHOOK_CALL_PREV(HookDup3, oldfd, newfd, flags);
    if (fd >= 0 && oldfd != newfd) {
        if (st) RegisterVfd(fd, std::move(st));
        else UnregisterVfd(fd);
    }
    return fd;
}

int HookFcntl(int fd, int cmd, ...) {
    BYTEHOOK_STACK_SCOPE();
    va_list ap;
    va_start(ap, cmd);
    void *arg = va_arg(ap, void *);
    va_end(ap);
    auto prev = reinterpret_cast<int (*)(int, int, ...)>(
            bytehook_get_prev_func(reinterpret_cast<void *>(&HookFcntl)));
    const int res = prev(fd, cmd, arg);
    if (res >= 0 && (cmd == F_DUPFD || cmd == F_DUPFD_CLOEXEC)) {
        if (auto st = LookupVfd(fd)) RegisterVfd(res, std::move(st));
    }
    return res;
}

// 占位 fd 是 /dev/null，sendfile 读到 0 字节会让 copy_file 死循环
ssize_t HookSendfile(int out_fd, int in_fd, off_t *offset, size_t count) {
    BYTEHOOK_STACK_SCOPE();
    if (LookupVfd(in_fd)) return Fail<ssize_t>(EINVAL, -1);
    return BYTEHOOK_CALL_PREV(HookSendfile, out_fd, in_fd, offset, count);
}

// ── 崩溃接管 ──

sighandler_t HookSignal(int sig, sighandler_t handler) {
    BYTEHOOK_STACK_SCOPE();
    sighandler_t prev = SIG_ERR;
    if (crash::OnSignal(sig, handler, &prev)) return prev;
    return BYTEHOOK_CALL_PREV(HookSignal, sig, handler);
}

void HookExit(int status) {
    BYTEHOOK_STACK_SCOPE();
    crash::OnExit();
    BYTEHOOK_CALL_PREV(HookExit, status);
    _exit(status);
}

std::atomic<int> g_init_err{0};

void OnHookResult(bytehook_stub_t, int status, const char *caller, const char *sym, void *, void *, void *) {
    if (status == BYTEHOOK_STATUS_CODE_OK || status == BYTEHOOK_STATUS_CODE_NOSYM ||
        status == BYTEHOOK_STATUS_CODE_IGNORE) {
        return;
    }
    __android_log_print(ANDROID_LOG_ERROR, LOG_TAG, "hook failed: caller=%s sym=%s status=%d",
                        caller ? caller : "?", sym ? sym : "?", status);
    if ((status >= BYTEHOOK_STATUS_CODE_UNINIT && status <= BYTEHOOK_STATUS_CODE_INITERR_DLMTR) ||
        status == BYTEHOOK_STATUS_CODE_INITERR_CFI || status == BYTEHOOK_STATUS_CODE_INITERR_SAFE ||
        status == BYTEHOOK_STATUS_CODE_INITERR_HUB) {
        int expected = 0;
        g_init_err.compare_exchange_strong(expected, status);
    }
}

bool InitShadowHook(std::string *err) {
#if defined(__aarch64__)
    // libbytehook 依赖 libshadowhook，此时已加载；Java 侧 ByteHook.init 同样先以 SHARED 模式初始化它
    void *h = dlopen("libshadowhook.so", RTLD_NOW | RTLD_NOLOAD);
    auto init = h ? reinterpret_cast<int (*)(int, bool)>(dlsym(h, "shadowhook_init")) : nullptr;
    if (!init) {
        *err = "shadowhook_init not found";
        return false;
    }
    const int rc = init(0 /* SHADOWHOOK_MODE_SHARED */, false);
    if (rc != 0) {
        *err = "shadowhook_init rc=" + std::to_string(rc);
        return false;
    }
#else
    (void) err;
#endif
    return true;
}

} // namespace

bool InstallHooks(std::string *err, void (*on_stage)(int32_t)) {
    static std::atomic<bool> installed{false};
    if (installed.load(std::memory_order_acquire)) return true;
    if (on_stage) on_stage(wproto::kStageShadowHook);
    if (!InitShadowHook(err)) return false;
    if (on_stage) on_stage(wproto::kStageByteHook);
    const int rc = bytehook_init(BYTEHOOK_MODE_AUTOMATIC, false);
    if (rc != BYTEHOOK_STATUS_CODE_OK) {
        *err = "bytehook_init rc=" + std::to_string(rc);
        return false;
    }

    struct Spec {
        const char *sym;
        void *fn;
    };
#define H(sym, fn) {sym, reinterpret_cast<void *>(&fn)}
    const Spec specs[] = {
            H("stat", HookStat), H("lstat", HookLstat), H("fstatat", HookFstatat),
            H("access", HookAccess), H("faccessat", HookFaccessat),
            H("realpath", HookRealpath), H("readlink", HookReadlink),
            H("opendir", HookOpendir), H("fdopendir", HookFdopendir),
            H("readdir", HookReaddir), H("closedir", HookClosedir),
            H("fopen", HookFopen), H("fopen64", HookFopen), H("fdopen", HookFdopen),
            H("open", HookOpen), H("open64", HookOpen), H("__open_2", HookOpen2),
            H("openat", HookOpenat), H("openat64", HookOpenat), H("__openat_2", HookOpenat2),
            H("mkdir", HookMkdir), H("rename", HookRename), H("remove", HookRemove),
            H("unlink", HookUnlink), H("rmdir", HookRmdir), H("unlinkat", HookUnlinkat),
            H("truncate", HookTruncate), H("utimensat", HookUtimensat), H("fchmodat", HookFchmodat),
            H("statvfs", HookStatvfs), H("pathconf", HookPathconf),
            H("symlink", HookSymlink), H("link", HookLink),
            H("read", HookRead), H("__read_chk", HookReadChk),
            H("pread", HookPread), H("pread64", HookPread),
            H("lseek", HookLseek), H("lseek64", HookLseek), H("fstat", HookFstat),
            H("mmap", HookMmap), H("mmap64", HookMmap), H("munmap", HookMunmap),
            H("close", HookClose), H("dup", HookDup), H("dup2", HookDup2), H("dup3", HookDup3),
            H("fcntl", HookFcntl), H("sendfile", HookSendfile), H("sendfile64", HookSendfile),
            H("signal", HookSignal), H("_Exit", HookExit),
    };
#undef H

    std::vector<bytehook_stub_t> stubs;
    for (const auto &s: specs) {
        bytehook_stub_t stub = bytehook_hook_partial(IsTargetCaller, nullptr, nullptr, s.sym, s.fn,
                                                     OnHookResult, nullptr);
        if (!stub || g_init_err.load() != 0) {
            *err = std::string("hook ") + s.sym + " failed, init_err=" + std::to_string(g_init_err.load());
            if (stub) bytehook_unhook(stub);
            for (auto st: stubs) bytehook_unhook(st);
            return false;
        }
        stubs.push_back(stub);
    }
    if (on_stage) on_stage(wproto::kStageCrashInit);
    crash::Init();
    installed.store(true, std::memory_order_release);
    __android_log_print(ANDROID_LOG_INFO, LOG_TAG, "installed %zu hooks", stubs.size());
    return true;
}

} // namespace maameow::vfs
