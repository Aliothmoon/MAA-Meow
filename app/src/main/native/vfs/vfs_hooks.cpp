#include "vfs_hooks.h"

#include "pack_reader.h"
#include "vfs_mount.h"

#include <android/log.h>
#include <android/sharedmem.h>
#include <atomic>
#include <bytehook.h>
#include <climits>
#include <cstdarg>
#include <cstdio>
#include <cstdlib>
#include <cstring>
#include <dirent.h>
#include <errno.h>
#include <fcntl.h>
#include <memory>
#include <mutex>
#include <string>
#include <sys/mman.h>
#include <sys/stat.h>
#include <unistd.h>
#include <unordered_map>
#include <unordered_set>
#include <vector>

#define HOOK_TAG "MaaVfsHook"
#define HLOGI(...) __android_log_print(ANDROID_LOG_INFO, HOOK_TAG, __VA_ARGS__)
#define HLOGW(...) __android_log_print(ANDROID_LOG_WARN, HOOK_TAG, __VA_ARGS__)
#define HLOGE(...) __android_log_print(ANDROID_LOG_ERROR, HOOK_TAG, __VA_ARGS__)

namespace maavfs {

namespace {

PackOverlay g_overlay;
VfsMountTable g_mounts;
std::atomic<bool> g_hooks_installed{false};
std::mutex g_init_mu;

// ── 仅拦截 MaaCore 依赖链的 5 个 App 自有库，绝不碰 ART / Binder / 系统库 ──
bool IsTargetCaller(const char *caller_path, void *) {
    if (!caller_path) return false;
    const char *base = std::strrchr(caller_path, '/');
    base = base ? (base + 1) : caller_path;
    return std::strcmp(base, "libMaaCore.so") == 0 ||
           std::strcmp(base, "libMaaUtils.so") == 0 ||
           std::strcmp(base, "libonnxruntime.so") == 0 ||
           std::strcmp(base, "libopencv_world4.so") == 0 ||
           std::strcmp(base, "libc++_shared.so") == 0;
}

bool IsWriteOpenFlags(int flags) {
    int acc = flags & O_ACCMODE;
    return acc == O_WRONLY || acc == O_RDWR || (flags & (O_CREAT | O_TRUNC | O_APPEND)) != 0;
}

bool IsWriteFopenMode(const char *mode) {
    if (!mode) return false;
    for (const char *p = mode; *p; ++p) {
        if (*p == 'w' || *p == 'a' || *p == '+') return true;
    }
    return false;
}

void FillStatDir(struct stat *st) {
    std::memset(st, 0, sizeof(*st));
    st->st_mode = S_IFDIR | 0555;
    st->st_nlink = 2;
    st->st_blksize = 4096;
}

void FillStatFile(struct stat *st, uint64_t size) {
    std::memset(st, 0, sizeof(*st));
    st->st_mode = S_IFREG | 0444;
    st->st_nlink = 1;
    st->st_size = static_cast<off_t>(size);
    st->st_blksize = 4096;
    st->st_blocks = static_cast<blkcnt_t>((size + 511u) / 512u);
}

// ── 虚拟目录流表 (VfsDir) ──
struct VfsDir {
    std::vector<DirListItem> items;
    size_t cursor = 0;
    struct dirent current{};
};

std::mutex g_dir_mu;
std::unordered_set<VfsDir *> g_vfs_dirs;
std::atomic<uint32_t> g_vfs_dir_count{0};

DIR *RegisterVfsDir(std::unique_ptr<VfsDir> vd) {
    VfsDir *raw = vd.release();
    {
        std::lock_guard lock(g_dir_mu);
        g_vfs_dirs.insert(raw);
        g_vfs_dir_count.fetch_add(1, std::memory_order_release);
    }
    return reinterpret_cast<DIR *>(raw);
}

VfsDir *LookupVfsDir(DIR *dir) {
    if (!dir || g_vfs_dir_count.load(std::memory_order_acquire) == 0) return nullptr;
    auto *cand = reinterpret_cast<VfsDir *>(dir);
    std::lock_guard lock(g_dir_mu);
    return g_vfs_dirs.count(cand) ? cand : nullptr;
}

bool CloseVfsDir(DIR *dir) {
    if (!dir || g_vfs_dir_count.load(std::memory_order_acquire) == 0) return false;
    auto *cand = reinterpret_cast<VfsDir *>(dir);
    std::unique_ptr<VfsDir> owned;
    {
        std::lock_guard lock(g_dir_mu);
        auto it = g_vfs_dirs.find(cand);
        if (it == g_vfs_dirs.end()) return false;
        g_vfs_dirs.erase(it);
        g_vfs_dir_count.fetch_sub(1, std::memory_order_release);
        owned.reset(cand);
    }
    return true;
}

ssize_t PreadRetryEintr(int fd, void *buf, size_t count, off64_t offset) {
    ssize_t n;
    do {
        n = pread64(fd, buf, count, offset);
    } while (n < 0 && errno == EINTR);
    return n;
}

bool ComputeSeekPos(int64_t cur, int64_t size, int64_t offset, int whence, int64_t *out) {
    int64_t base = 0;
    if (whence == SEEK_SET) base = 0;
    else if (whence == SEEK_CUR) base = cur;
    else if (whence == SEEK_END) base = size;
    else {
        errno = EINVAL;
        return false;
    }
    int64_t next = 0;
    if (__builtin_add_overflow(base, offset, &next) || next < 0) {
        errno = EINVAL;
        return false;
    }
    *out = next;
    return true;
}

// ── 虚拟只读 fd 表（覆盖 STORED 直映 / deflate 内存解压 / VFS 目录 fd）──
enum class VfdKind {
    STORED_FILE = 0,
    MEM_FILE,
    VIRTUAL_DIR,
};

struct VirtualFdState {
    VfdKind kind = VfdKind::STORED_FILE;
    std::shared_ptr<PackArchive> archive;
    uint64_t abs_offset = 0;
    std::shared_ptr<std::vector<uint8_t>> mem_data;
    int shm_fd = -1;
    uint64_t raw_size = 0;
    uint64_t pos = 0;
    std::mutex mu;
    std::vector<DirListItem> dir_items;

    ~VirtualFdState() {
        if (shm_fd >= 0) close(shm_fd);
    }
};

std::mutex g_vfd_mu;
std::unordered_map<int, std::shared_ptr<VirtualFdState>> g_vfd_table;
std::atomic<uint32_t> g_vfd_count{0};

std::shared_ptr<VirtualFdState> LookupVfd(int fd) {
    if (fd < 0 || g_vfd_count.load(std::memory_order_acquire) == 0) return nullptr;
    std::lock_guard lock(g_vfd_mu);
    auto it = g_vfd_table.find(fd);
    return it != g_vfd_table.end() ? it->second : nullptr;
}

void RegisterVfd(int fd, std::shared_ptr<VirtualFdState> st) {
    std::lock_guard lock(g_vfd_mu);
    auto [_, inserted] = g_vfd_table.insert_or_assign(fd, std::move(st));
    if (inserted) g_vfd_count.fetch_add(1, std::memory_order_release);
}

bool UnregisterVfd(int fd) {
    if (fd < 0 || g_vfd_count.load(std::memory_order_acquire) == 0) return false;
    std::lock_guard lock(g_vfd_mu);
    auto it = g_vfd_table.find(fd);
    if (it == g_vfd_table.end()) return false;
    g_vfd_table.erase(it);
    g_vfd_count.fetch_sub(1, std::memory_order_release);
    return true;
}

// ── 非页对齐 mmap 的向下取整追踪表（仅在 APK 内 pack 非页对齐时触发）──
struct MmapFixup {
    void *real_base = nullptr;
    size_t real_len = 0;
};

std::mutex g_mmap_mu;
std::unordered_map<void *, MmapFixup> g_mmap_fixups;
std::atomic<uint32_t> g_mmap_fixup_count{0};

int CreateShmFromMemory(const uint8_t *data, size_t size, bool seal_read_only) {
    if (size == 0) return -1;
    int shm_fd = ASharedMemory_create("maavfs_ro", size);
    if (shm_fd < 0) return -1;
    fcntl(shm_fd, F_SETFD, FD_CLOEXEC);
    void *mem = mmap(nullptr, size, PROT_READ | PROT_WRITE, MAP_SHARED, shm_fd, 0);
    if (mem == MAP_FAILED) {
        close(shm_fd);
        return -1;
    }
    std::memcpy(mem, data, size);
    munmap(mem, size);
    if (seal_read_only) {
        ASharedMemory_setProt(shm_fd, PROT_READ);
    }
    return shm_fd;
}

int CreateShmFromFd(int src_fd, uint64_t abs_off, size_t copy_len, size_t shm_size,
                    bool seal_read_only) {
    if (shm_size == 0) return -1;
    int shm_fd = ASharedMemory_create("maavfs_mmap", shm_size);
    if (shm_fd < 0) return -1;
    fcntl(shm_fd, F_SETFD, FD_CLOEXEC);
    void *mem = mmap(nullptr, shm_size, PROT_READ | PROT_WRITE, MAP_SHARED, shm_fd, 0);
    if (mem == MAP_FAILED) {
        close(shm_fd);
        return -1;
    }
    auto *dst = static_cast<uint8_t *>(mem);
    size_t done = 0;
    while (done < copy_len) {
        ssize_t n = PreadRetryEintr(src_fd, dst + done, copy_len - done,
                                    static_cast<off64_t>(abs_off + done));
        if (n <= 0) {
            munmap(mem, shm_size);
            close(shm_fd);
            return -1;
        }
        done += static_cast<size_t>(n);
    }
    munmap(mem, shm_size);
    if (seal_read_only) {
        ASharedMemory_setProt(shm_fd, PROT_READ);
    }
    return shm_fd;
}

int OpenVirtualDirAsFd(std::vector<DirListItem> items, int flags) {
    int open_flags = O_RDONLY | ((flags & O_CLOEXEC) ? O_CLOEXEC : 0);
    int vfd = open("/dev/null", open_flags);
    if (vfd < 0) return -1;
    auto st = std::make_shared<VirtualFdState>();
    st->kind = VfdKind::VIRTUAL_DIR;
    st->dir_items = std::move(items);
    RegisterVfd(vfd, std::move(st));
    return vfd;
}

ssize_t ReadVirtualFdLocked(const std::shared_ptr<VirtualFdState> &st, void *buf, size_t count) {
    if (st->kind == VfdKind::VIRTUAL_DIR) {
        errno = EISDIR;
        return -1;
    }
    std::lock_guard lock(st->mu);
    if (st->pos >= st->raw_size) return 0;
    const uint64_t remain = st->raw_size - st->pos;
    const size_t to_read = count < remain ? count : static_cast<size_t>(remain);
    if (to_read == 0) return 0;
    if (st->kind == VfdKind::MEM_FILE) {
        std::memcpy(buf, st->mem_data->data() + st->pos, to_read);
        st->pos += to_read;
        return static_cast<ssize_t>(to_read);
    }
    ssize_t n = PreadRetryEintr(st->archive->Fd(), buf, to_read,
                                static_cast<off64_t>(st->abs_offset + st->pos));
    if (n > 0) st->pos += static_cast<uint64_t>(n);
    return n;
}

// 供 fopen 与 fdopen 复用的统一 funopen64 适配器（fd == -1 表示纯流，无需解绑虚拟 fd）
struct VfdFileCookie {
    std::shared_ptr<VirtualFdState> state;
    int fd = -1;
};

int VfdCookieRead(void *cookie, char *buf, int len) {
    if (len <= 0) return 0;
    auto *c = static_cast<VfdFileCookie *>(cookie);
    ssize_t n = ReadVirtualFdLocked(c->state, buf, static_cast<size_t>(len));
    return n < 0 ? -1 : static_cast<int>(n);
}

fpos64_t VfdCookieSeek(void *cookie, fpos64_t offset, int whence) {
    auto *c = static_cast<VfdFileCookie *>(cookie);
    std::lock_guard lock(c->state->mu);
    int64_t next = 0;
    if (!ComputeSeekPos(static_cast<int64_t>(c->state->pos),
                        static_cast<int64_t>(c->state->raw_size),
                        static_cast<int64_t>(offset), whence, &next)) {
        return -1;
    }
    c->state->pos = static_cast<uint64_t>(next);
    return static_cast<fpos64_t>(next);
}

int VfdCookieClose(void *cookie) {
    auto *c = static_cast<VfdFileCookie *>(cookie);
    int fd = c->fd;
    delete c;
    if (fd >= 0) {
        UnregisterVfd(fd);
        return close(fd);
    }
    return 0;
}

std::shared_ptr<VirtualFdState> BuildPackEntryState(const OverlayFileResult &res) {
    auto st = std::make_shared<VirtualFdState>();
    st->raw_size = res.entry.raw_size;
    st->pos = 0;
    if (res.entry.codec == kPackCodecStored) {
        st->kind = VfdKind::STORED_FILE;
        st->archive = res.archive;
        st->abs_offset = res.archive->AbsoluteDataOffset(res.entry);
        return st;
    }
    auto data = std::make_shared<std::vector<uint8_t>>();
    if (!res.archive->ReadFileAlloc(res.entry, *data)) {
        errno = EIO;
        return nullptr;
    }
    st->kind = VfdKind::MEM_FILE;
    st->mem_data = std::move(data);
    return st;
}

int OpenPackEntryAsFd(const OverlayFileResult &res, int flags) {
    auto st = BuildPackEntryState(res);
    if (!st) return -1;
    int open_flags = O_RDONLY | ((flags & O_CLOEXEC) ? O_CLOEXEC : 0);
    int vfd = open("/dev/null", open_flags);
    if (vfd < 0) return -1;
    RegisterVfd(vfd, std::move(st));
    return vfd;
}

FILE *OpenPackEntryAsStream(const OverlayFileResult &res) {
    auto st = BuildPackEntryState(res);
    if (!st) return nullptr;
    auto *cookie = new VfdFileCookie{std::move(st), -1};
    FILE *fp = funopen64(cookie, VfdCookieRead, nullptr, VfdCookieSeek, VfdCookieClose);
    if (!fp) {
        delete cookie;
        errno = ENOMEM;
        return nullptr;
    }
    return fp;
}

// ═══════════════════════════════════════════════════════════════
//  ByteHook 拦截实现
// ═══════════════════════════════════════════════════════════════

int HandleStatRoute(const VfsRoute &route, struct stat *st, bool follow_links) {
    switch (route.kind) {
        case RouteKind::VIRTUAL_DIR:
            FillStatDir(st);
            return 0;
        case RouteKind::PACK_OVERLAY: {
            if (route.rel_path.empty() || g_overlay.ExistsDir(route.rel_path)) {
                FillStatDir(st);
                return 0;
            }
            auto f = g_overlay.LookupFile(route.rel_path);
            if (f.found) {
                FillStatFile(st, f.entry.raw_size);
                return 0;
            }
            errno = ENOENT;
            return -1;
        }
        case RouteKind::BIND_RW:
            return follow_links ? stat(route.real_path.c_str(), st)
                                : lstat(route.real_path.c_str(), st);
        case RouteKind::NOT_FOUND:
        case RouteKind::PASSTHROUGH:
            errno = ENOENT;
            return -1;
    }
}

int HookStat(const char *path, struct stat *st) {
    BYTEHOOK_STACK_SCOPE();
    if (!VfsMountTable::IsVfsPath(path)) {
        return BYTEHOOK_CALL_PREV(HookStat, path, st);
    }
    return HandleStatRoute(g_mounts.Resolve(path), st, true);
}

int HookLstat(const char *path, struct stat *st) {
    BYTEHOOK_STACK_SCOPE();
    if (!VfsMountTable::IsVfsPath(path)) {
        return BYTEHOOK_CALL_PREV(HookLstat, path, st);
    }
    return HandleStatRoute(g_mounts.Resolve(path), st, false);
}

int HookFstatat(int dirfd, const char *path, struct stat *st, int flags) {
    BYTEHOOK_STACK_SCOPE();
    if (!VfsMountTable::IsVfsPath(path)) {
        return BYTEHOOK_CALL_PREV(HookFstatat, dirfd, path, st, flags);
    }
    return HandleStatRoute(g_mounts.Resolve(path), st, (flags & AT_SYMLINK_NOFOLLOW) == 0);
}

int HandleAccessRoute(const VfsRoute &route, int mode) {
    switch (route.kind) {
        case RouteKind::VIRTUAL_DIR:
            if (mode & W_OK) {
                errno = EROFS;
                return -1;
            }
            return 0;
        case RouteKind::PACK_OVERLAY: {
            if (mode & W_OK) {
                errno = EROFS;
                return -1;
            }
            if (route.rel_path.empty() || g_overlay.ExistsDir(route.rel_path)) return 0;
            if (g_overlay.LookupFile(route.rel_path).found) return 0;
            errno = ENOENT;
            return -1;
        }
        case RouteKind::BIND_RW:
            return access(route.real_path.c_str(), mode);
        default:
            errno = ENOENT;
            return -1;
    }
}

int HookAccess(const char *path, int mode) {
    BYTEHOOK_STACK_SCOPE();
    if (!VfsMountTable::IsVfsPath(path)) {
        return BYTEHOOK_CALL_PREV(HookAccess, path, mode);
    }
    return HandleAccessRoute(g_mounts.Resolve(path), mode);
}

int HookFaccessat(int dirfd, const char *path, int mode, int flags) {
    BYTEHOOK_STACK_SCOPE();
    if (!VfsMountTable::IsVfsPath(path)) {
        return BYTEHOOK_CALL_PREV(HookFaccessat, dirfd, path, mode, flags);
    }
    return HandleAccessRoute(g_mounts.Resolve(path), mode);
}

char *HookRealpath(const char *path, char *resolved) {
    BYTEHOOK_STACK_SCOPE();
    if (!VfsMountTable::IsVfsPath(path)) {
        return BYTEHOOK_CALL_PREV(HookRealpath, path, resolved);
    }
    VfsRoute route = g_mounts.Resolve(path);
    if (route.kind == RouteKind::BIND_RW) {
        return realpath(route.real_path.c_str(), resolved);
    }
    struct stat st{};
    if (HandleStatRoute(route, &st, true) != 0) {
        return nullptr;
    }
    if (route.norm_vfs_path.size() >= PATH_MAX) {
        errno = ENAMETOOLONG;
        return nullptr;
    }
    char *out = resolved ? resolved : static_cast<char *>(std::malloc(PATH_MAX));
    if (!out) {
        errno = ENOMEM;
        return nullptr;
    }
    std::memcpy(out, route.norm_vfs_path.c_str(), route.norm_vfs_path.size() + 1);
    return out;
}

ssize_t HookReadlink(const char *path, char *buf, size_t bufsiz) {
    BYTEHOOK_STACK_SCOPE();
    if (!VfsMountTable::IsVfsPath(path)) {
        return BYTEHOOK_CALL_PREV(HookReadlink, path, buf, bufsiz);
    }
    VfsRoute route = g_mounts.Resolve(path);
    if (route.kind == RouteKind::BIND_RW) {
        return readlink(route.real_path.c_str(), buf, bufsiz);
    }
    struct stat st{};
    if (HandleStatRoute(route, &st, false) != 0) {
        return -1;
    }
    // 虚拟只读层无符号链接，按 POSIX 返回 EINVAL
    errno = EINVAL;
    return -1;
}

bool CollectRouteDirEntries(const VfsRoute &route, std::vector<DirListItem> &out) {
    if (route.kind == RouteKind::VIRTUAL_DIR) {
        out.clear();
        out.reserve(route.virtual_children.size());
        for (const auto &c : route.virtual_children) {
            out.push_back({c, true});
        }
        return true;
    }
    if (route.kind == RouteKind::PACK_OVERLAY) {
        return g_overlay.ListDir(route.rel_path, out);
    }
    return false;
}

DIR *HookOpendir(const char *path) {
    BYTEHOOK_STACK_SCOPE();
    if (!VfsMountTable::IsVfsPath(path)) {
        return BYTEHOOK_CALL_PREV(HookOpendir, path);
    }
    VfsRoute route = g_mounts.Resolve(path);
    if (route.kind == RouteKind::BIND_RW) {
        return opendir(route.real_path.c_str());
    }
    auto vd = std::make_unique<VfsDir>();
    if (CollectRouteDirEntries(route, vd->items)) {
        return RegisterVfsDir(std::move(vd));
    }
    if (route.kind == RouteKind::PACK_OVERLAY && g_overlay.LookupFile(route.rel_path).found) {
        errno = ENOTDIR;
    } else {
        errno = ENOENT;
    }
    return nullptr;
}

struct dirent *HookReaddir(DIR *dir) {
    BYTEHOOK_STACK_SCOPE();
    VfsDir *vd = LookupVfsDir(dir);
    if (!vd) {
        return BYTEHOOK_CALL_PREV(HookReaddir, dir);
    }
    if (vd->cursor >= vd->items.size()) {
        return nullptr;
    }
    const DirListItem &item = vd->items[vd->cursor++];
    std::memset(&vd->current, 0, sizeof(vd->current));
    vd->current.d_ino = static_cast<ino_t>(vd->cursor);
    vd->current.d_off = static_cast<off_t>(vd->cursor);
    vd->current.d_reclen = sizeof(vd->current);
    vd->current.d_type = item.is_dir ? DT_DIR : DT_REG;
    const size_t copy_len = item.name.size() < sizeof(vd->current.d_name) - 1
                            ? item.name.size()
                            : sizeof(vd->current.d_name) - 1;
    std::memcpy(vd->current.d_name, item.name.data(), copy_len);
    vd->current.d_name[copy_len] = '\0';
    return &vd->current;
}

int HookClosedir(DIR *dir) {
    BYTEHOOK_STACK_SCOPE();
    if (CloseVfsDir(dir)) {
        return 0;
    }
    return BYTEHOOK_CALL_PREV(HookClosedir, dir);
}

FILE *HookFopen(const char *path, const char *mode) {
    BYTEHOOK_STACK_SCOPE();
    if (!VfsMountTable::IsVfsPath(path)) {
        return BYTEHOOK_CALL_PREV(HookFopen, path, mode);
    }
    VfsRoute route = g_mounts.Resolve(path);
    switch (route.kind) {
        case RouteKind::PACK_OVERLAY: {
            if (IsWriteFopenMode(mode)) {
                errno = EROFS;
                return nullptr;
            }
            auto res = g_overlay.LookupFile(route.rel_path);
            if (!res.found) {
                errno = g_overlay.ExistsDir(route.rel_path) ? EISDIR : ENOENT;
                return nullptr;
            }
            return OpenPackEntryAsStream(res);
        }
        case RouteKind::BIND_RW:
            return fopen(route.real_path.c_str(), mode);
        case RouteKind::VIRTUAL_DIR:
            errno = IsWriteFopenMode(mode) ? EROFS : EISDIR;
            return nullptr;
        default:
            errno = ENOENT;
            return nullptr;
    }
}

int HandleOpenRoute(const VfsRoute &route, int flags, mode_t mode) {
    switch (route.kind) {
        case RouteKind::VIRTUAL_DIR: {
            if (IsWriteOpenFlags(flags)) {
                errno = EROFS;
                return -1;
            }
            std::vector<DirListItem> items;
            CollectRouteDirEntries(route, items);
            return OpenVirtualDirAsFd(std::move(items), flags);
        }
        case RouteKind::PACK_OVERLAY: {
            if (IsWriteOpenFlags(flags)) {
                errno = EROFS;
                return -1;
            }
            std::vector<DirListItem> items;
            if (CollectRouteDirEntries(route, items)) {
                return OpenVirtualDirAsFd(std::move(items), flags);
            }
            auto res = g_overlay.LookupFile(route.rel_path);
            if (!res.found) {
                errno = ENOENT;
                return -1;
            }
            if ((flags & O_DIRECTORY) != 0) {
                errno = ENOTDIR;
                return -1;
            }
            return OpenPackEntryAsFd(res, flags);
        }
        case RouteKind::BIND_RW:
            return open(route.real_path.c_str(), flags, mode);
        default:
            errno = ENOENT;
            return -1;
    }
}

int HookOpen(const char *path, int flags, ...) {
    BYTEHOOK_STACK_SCOPE();
    mode_t mode = 0;
    bool has_mode = (flags & O_CREAT) != 0 || (flags & O_TMPFILE) == O_TMPFILE;
    if (has_mode) {
        va_list ap;
        va_start(ap, flags);
        mode = static_cast<mode_t>(va_arg(ap, int));
        va_end(ap);
    }
    if (!VfsMountTable::IsVfsPath(path)) {
        auto prev = reinterpret_cast<int (*)(const char *, int, ...)>(
                bytehook_get_prev_func(reinterpret_cast<void *>(&HookOpen)));
        return has_mode ? prev(path, flags, mode) : prev(path, flags);
    }
    return HandleOpenRoute(g_mounts.Resolve(path), flags, mode);
}

int HookOpen2(const char *path, int flags) {
    BYTEHOOK_STACK_SCOPE();
    if (!VfsMountTable::IsVfsPath(path)) {
        return BYTEHOOK_CALL_PREV(HookOpen2, path, flags);
    }
    return HandleOpenRoute(g_mounts.Resolve(path), flags, 0);
}

int HookOpenat(int dirfd, const char *path, int flags, ...) {
    BYTEHOOK_STACK_SCOPE();
    mode_t mode = 0;
    bool has_mode = (flags & O_CREAT) != 0 || (flags & O_TMPFILE) == O_TMPFILE;
    if (has_mode) {
        va_list ap;
        va_start(ap, flags);
        mode = static_cast<mode_t>(va_arg(ap, int));
        va_end(ap);
    }
    if (!VfsMountTable::IsVfsPath(path)) {
        auto prev = reinterpret_cast<int (*)(int, const char *, int, ...)>(
                bytehook_get_prev_func(reinterpret_cast<void *>(&HookOpenat)));
        return has_mode ? prev(dirfd, path, flags, mode) : prev(dirfd, path, flags);
    }
    return HandleOpenRoute(g_mounts.Resolve(path), flags, mode);
}

int HookOpenat2(int dirfd, const char *path, int flags) {
    BYTEHOOK_STACK_SCOPE();
    if (!VfsMountTable::IsVfsPath(path)) {
        return BYTEHOOK_CALL_PREV(HookOpenat2, dirfd, path, flags);
    }
    return HandleOpenRoute(g_mounts.Resolve(path), flags, 0);
}

FILE *HookFdopen(int fd, const char *mode) {
    BYTEHOOK_STACK_SCOPE();
    auto st = LookupVfd(fd);
    if (!st) {
        return BYTEHOOK_CALL_PREV(HookFdopen, fd, mode);
    }
    if (!mode) {
        errno = EINVAL;
        return nullptr;
    }
    if (IsWriteFopenMode(mode)) {
        errno = EROFS;
        return nullptr;
    }
    if (st->kind == VfdKind::VIRTUAL_DIR) {
        errno = EISDIR;
        return nullptr;
    }
    auto *cookie = new VfdFileCookie{std::move(st), fd};
    FILE *fp = funopen64(cookie, VfdCookieRead, nullptr, VfdCookieSeek, VfdCookieClose);
    if (!fp) {
        delete cookie;
        errno = ENOMEM;
        return nullptr;
    }
    return fp;
}

DIR *HookFdopendir(int fd) {
    BYTEHOOK_STACK_SCOPE();
    auto st = LookupVfd(fd);
    if (!st) {
        return BYTEHOOK_CALL_PREV(HookFdopendir, fd);
    }
    if (st->kind != VfdKind::VIRTUAL_DIR) {
        errno = ENOTDIR;
        return nullptr;
    }
    auto vd = std::make_unique<VfsDir>();
    vd->items = st->dir_items;
    // POSIX fdopendir 成功后接管 fd，立即解绑并释放占位 fd
    UnregisterVfd(fd);
    close(fd);
    return RegisterVfsDir(std::move(vd));
}

ssize_t HookRead(int fd, void *buf, size_t count) {
    BYTEHOOK_STACK_SCOPE();
    auto st = LookupVfd(fd);
    if (!st) {
        return BYTEHOOK_CALL_PREV(HookRead, fd, buf, count);
    }
    return ReadVirtualFdLocked(st, buf, count);
}

ssize_t HookReadChk(int fd, void *buf, size_t count, size_t buf_size) {
    BYTEHOOK_STACK_SCOPE();
    auto st = LookupVfd(fd);
    if (!st) {
        return BYTEHOOK_CALL_PREV(HookReadChk, fd, buf, count, buf_size);
    }
    if (count > buf_size) abort();
    return ReadVirtualFdLocked(st, buf, count);
}

ssize_t HookPread(int fd, void *buf, size_t count, off_t offset) {
    BYTEHOOK_STACK_SCOPE();
    auto st = LookupVfd(fd);
    if (!st) {
        return BYTEHOOK_CALL_PREV(HookPread, fd, buf, count, offset);
    }
    if (st->kind == VfdKind::VIRTUAL_DIR) {
        errno = EISDIR;
        return -1;
    }
    if (offset < 0) {
        errno = EINVAL;
        return -1;
    }
    const uint64_t uoff = static_cast<uint64_t>(offset);
    if (uoff >= st->raw_size) return 0;
    const uint64_t remain = st->raw_size - uoff;
    const size_t to_read = count < remain ? count : static_cast<size_t>(remain);
    if (to_read == 0) return 0;
    if (st->kind == VfdKind::MEM_FILE) {
        std::memcpy(buf, st->mem_data->data() + uoff, to_read);
        return static_cast<ssize_t>(to_read);
    }
    return PreadRetryEintr(st->archive->Fd(), buf, to_read,
                           static_cast<off64_t>(st->abs_offset + uoff));
}

off_t HookLseek(int fd, off_t offset, int whence) {
    BYTEHOOK_STACK_SCOPE();
    auto st = LookupVfd(fd);
    if (!st) {
        return BYTEHOOK_CALL_PREV(HookLseek, fd, offset, whence);
    }
    if (st->kind == VfdKind::VIRTUAL_DIR) {
        errno = EISDIR;
        return static_cast<off_t>(-1);
    }
    std::lock_guard lock(st->mu);
    int64_t next = 0;
    if (!ComputeSeekPos(static_cast<int64_t>(st->pos), static_cast<int64_t>(st->raw_size),
                        static_cast<int64_t>(offset), whence, &next)) {
        return static_cast<off_t>(-1);
    }
    st->pos = static_cast<uint64_t>(next);
    return static_cast<off_t>(st->pos);
}

int HookFstat(int fd, struct stat *st) {
    BYTEHOOK_STACK_SCOPE();
    auto vfd = LookupVfd(fd);
    if (!vfd) {
        return BYTEHOOK_CALL_PREV(HookFstat, fd, st);
    }
    if (vfd->kind == VfdKind::VIRTUAL_DIR) {
        FillStatDir(st);
    } else {
        FillStatFile(st, vfd->raw_size);
    }
    return 0;
}

void *HookMmap(void *addr, size_t length, int prot, int flags, int fd, off_t offset) {
    BYTEHOOK_STACK_SCOPE();
    auto vfd = LookupVfd(fd);
    if (!vfd) {
        return BYTEHOOK_CALL_PREV(HookMmap, addr, length, prot, flags, fd, offset);
    }
    if (vfd->kind == VfdKind::VIRTUAL_DIR) {
        errno = ENODEV;
        return MAP_FAILED;
    }
    if ((prot & PROT_WRITE) != 0 && (flags & MAP_SHARED) != 0) {
        errno = EACCES;
        return MAP_FAILED;
    }
    if (offset < 0 || length == 0) {
        errno = EINVAL;
        return MAP_FAILED;
    }

    const long ps_raw = sysconf(_SC_PAGESIZE);
    const uint64_t page_sz = ps_raw > 0 ? static_cast<uint64_t>(ps_raw) : 4096u;
    const uint64_t uoff = static_cast<uint64_t>(offset);
    if ((uoff & (page_sz - 1u)) != 0 || vfd->raw_size == 0 || uoff >= vfd->raw_size) {
        errno = EINVAL;
        return MAP_FAILED;
    }
    const uint64_t max_end = (vfd->raw_size <= UINT64_MAX - (page_sz - 1u))
                             ? ((vfd->raw_size + page_sz - 1u) & ~(page_sz - 1u))
                             : vfd->raw_size;
    if (static_cast<uint64_t>(length) > max_end - uoff) {
        errno = EINVAL;
        return MAP_FAILED;
    }

    if (vfd->kind == VfdKind::MEM_FILE) {
        int shm_fd = -1;
        {
            std::lock_guard lock(vfd->mu);
            if (vfd->shm_fd < 0) {
                // 不对内部 ashmem 锁死 PROT_WRITE，确保 API 28-29 下 MAP_PRIVATE|PROT_WRITE 正常
                vfd->shm_fd = CreateShmFromMemory(
                        vfd->mem_data->data(), static_cast<size_t>(vfd->raw_size), false);
            }
            shm_fd = vfd->shm_fd;
        }
        if (shm_fd < 0) {
            errno = ENOMEM;
            return MAP_FAILED;
        }
        return mmap64(addr, length, prot, flags, shm_fd, static_cast<off64_t>(uoff));
    }

    const uint64_t abs_off = vfd->abs_offset + uoff;
    if ((abs_off & (page_sz - 1u)) == 0) {
        // Layer 1：16KB/页对齐快路径，直接零拷贝 mmap 底层 pack/apk 页缓存
        return mmap64(addr, length, prot, flags, vfd->archive->Fd(), static_cast<off64_t>(abs_off));
    }

    int fixed_mask = MAP_FIXED;
#ifdef MAP_FIXED_NOREPLACE
    fixed_mask |= MAP_FIXED_NOREPLACE;
#endif
    if ((flags & fixed_mask) != 0) {
        // Layer 3：MAP_FIXED 遇到非页对齐偏移，拷入页对齐 ASharedMemory 后按 MAP_FIXED 映射
        const uint64_t avail = vfd->raw_size - uoff;
        const size_t copy_len = static_cast<size_t>(
                static_cast<uint64_t>(length) < avail ? static_cast<uint64_t>(length) : avail);
        const bool seal_ro = (prot & PROT_WRITE) == 0;
        int shm_fd = CreateShmFromFd(vfd->archive->Fd(), abs_off, copy_len, length, seal_ro);
        if (shm_fd < 0) {
            errno = ENOMEM;
            return MAP_FAILED;
        }
        void *mapped = mmap64(addr, length, prot, flags, shm_fd, 0);
        int saved_errno = errno;
        close(shm_fd);
        if (mapped == MAP_FAILED) errno = saved_errno;
        return mapped;
    }

    // Layer 2：非页对齐兜底，向下取整映射并在 munmap 还原，保持零额外拷贝
    const uint64_t aligned_off = abs_off & ~(page_sz - 1u);
    const size_t delta = static_cast<size_t>(abs_off - aligned_off);
    if (length > SIZE_MAX - delta) {
        errno = EINVAL;
        return MAP_FAILED;
    }
    const size_t mapped_len = length + delta;
    void *base = mmap64(nullptr, mapped_len, prot, flags, vfd->archive->Fd(),
                        static_cast<off64_t>(aligned_off));
    if (base == MAP_FAILED) return MAP_FAILED;
    void *user_ptr = static_cast<uint8_t *>(base) + delta;
    {
        std::lock_guard lock(g_mmap_mu);
        auto [it, inserted] = g_mmap_fixups.insert_or_assign(user_ptr, MmapFixup{base, mapped_len});
        if (inserted) {
            g_mmap_fixup_count.fetch_add(1, std::memory_order_release);
        }
    }
    return user_ptr;
}

int HookMunmap(void *addr, size_t length) {
    BYTEHOOK_STACK_SCOPE();
    if (addr && g_mmap_fixup_count.load(std::memory_order_acquire) > 0) {
        MmapFixup fix{};
        bool found = false;
        {
            std::lock_guard lock(g_mmap_mu);
            auto it = g_mmap_fixups.find(addr);
            if (it != g_mmap_fixups.end()) {
                fix = it->second;
                g_mmap_fixups.erase(it);
                g_mmap_fixup_count.fetch_sub(1, std::memory_order_release);
                found = true;
            }
        }
        if (found) {
            return munmap(fix.real_base, fix.real_len);
        }
    }
    return BYTEHOOK_CALL_PREV(HookMunmap, addr, length);
}

int HookClose(int fd) {
    BYTEHOOK_STACK_SCOPE();
    UnregisterVfd(fd);
    return BYTEHOOK_CALL_PREV(HookClose, fd);
}

int HookDup(int oldfd) {
    BYTEHOOK_STACK_SCOPE();
    int newfd = BYTEHOOK_CALL_PREV(HookDup, oldfd);
    if (newfd >= 0) {
        if (auto st = LookupVfd(oldfd)) {
            RegisterVfd(newfd, std::move(st));
        }
    }
    return newfd;
}

int HookDup2(int oldfd, int newfd) {
    BYTEHOOK_STACK_SCOPE();
    auto st = LookupVfd(oldfd);
    int res = BYTEHOOK_CALL_PREV(HookDup2, oldfd, newfd);
    if (res >= 0 && oldfd != newfd) {
        if (st) {
            RegisterVfd(res, std::move(st));
        } else {
            UnregisterVfd(res);
        }
    }
    return res;
}

int HookDup3(int oldfd, int newfd, int flags) {
    BYTEHOOK_STACK_SCOPE();
    auto st = LookupVfd(oldfd);
    int res = BYTEHOOK_CALL_PREV(HookDup3, oldfd, newfd, flags);
    if (res >= 0 && oldfd != newfd) {
        if (st) {
            RegisterVfd(res, std::move(st));
        } else {
            UnregisterVfd(res);
        }
    }
    return res;
}

int HookFcntl(int fd, int cmd, ...) {
    BYTEHOOK_STACK_SCOPE();
    va_list ap;
    va_start(ap, cmd);
    void *arg = va_arg(ap, void *);
    va_end(ap);

    auto prev = reinterpret_cast<int (*)(int, int, ...)>(
            bytehook_get_prev_func(reinterpret_cast<void *>(&HookFcntl)));
    int res = prev(fd, cmd, arg);
    if (res >= 0 && (cmd == F_DUPFD || cmd == F_DUPFD_CLOEXEC)) {
        if (auto st = LookupVfd(fd)) {
            RegisterVfd(res, std::move(st));
        }
    }
    return res;
}

int HookMkdir(const char *path, mode_t mode) {
    BYTEHOOK_STACK_SCOPE();
    if (!VfsMountTable::IsVfsPath(path)) {
        return BYTEHOOK_CALL_PREV(HookMkdir, path, mode);
    }
    VfsRoute route = g_mounts.Resolve(path);
    if (route.kind == RouteKind::BIND_RW) {
        return mkdir(route.real_path.c_str(), mode);
    }
    if (route.kind == RouteKind::VIRTUAL_DIR) {
        errno = EEXIST;
        return -1;
    }
    errno = EROFS;
    return -1;
}

int HookRename(const char *oldpath, const char *newpath) {
    BYTEHOOK_STACK_SCOPE();
    if (!oldpath || !newpath) {
        errno = EFAULT;
        return -1;
    }
    const bool old_vfs = VfsMountTable::IsVfsPath(oldpath);
    const bool new_vfs = VfsMountTable::IsVfsPath(newpath);
    if (!old_vfs && !new_vfs) {
        return BYTEHOOK_CALL_PREV(HookRename, oldpath, newpath);
    }
    std::string real_old = oldpath;
    std::string real_new = newpath;
    if (old_vfs) {
        VfsRoute r = g_mounts.Resolve(oldpath);
        if (r.kind != RouteKind::BIND_RW) {
            errno = EROFS;
            return -1;
        }
        real_old = std::move(r.real_path);
    }
    if (new_vfs) {
        VfsRoute r = g_mounts.Resolve(newpath);
        if (r.kind != RouteKind::BIND_RW) {
            errno = EROFS;
            return -1;
        }
        real_new = std::move(r.real_path);
    }
    return rename(real_old.c_str(), real_new.c_str());
}

int HookRemove(const char *path) {
    BYTEHOOK_STACK_SCOPE();
    if (!VfsMountTable::IsVfsPath(path)) {
        return BYTEHOOK_CALL_PREV(HookRemove, path);
    }
    VfsRoute route = g_mounts.Resolve(path);
    if (route.kind == RouteKind::BIND_RW) {
        return remove(route.real_path.c_str());
    }
    errno = EROFS;
    return -1;
}

int HookUnlink(const char *path) {
    BYTEHOOK_STACK_SCOPE();
    if (!VfsMountTable::IsVfsPath(path)) {
        return BYTEHOOK_CALL_PREV(HookUnlink, path);
    }
    VfsRoute route = g_mounts.Resolve(path);
    if (route.kind == RouteKind::BIND_RW) {
        return unlink(route.real_path.c_str());
    }
    errno = EROFS;
    return -1;
}

int HookUnlinkat(int dirfd, const char *path, int flags) {
    BYTEHOOK_STACK_SCOPE();
    if (!VfsMountTable::IsVfsPath(path)) {
        return BYTEHOOK_CALL_PREV(HookUnlinkat, dirfd, path, flags);
    }
    VfsRoute route = g_mounts.Resolve(path);
    if (route.kind == RouteKind::BIND_RW) {
        return unlinkat(AT_FDCWD, route.real_path.c_str(), flags);
    }
    errno = EROFS;
    return -1;
}

std::vector<bytehook_stub_t> g_stubs;
std::atomic<int> g_hook_init_err{0};

void OnByteHookResult(bytehook_stub_t,
                      int status_code,
                      const char *caller_path_name,
                      const char *sym_name,
                      void *,
                      void *,
                      void *) {
    if (status_code == BYTEHOOK_STATUS_CODE_OK ||
        status_code == BYTEHOOK_STATUS_CODE_NOSYM ||
        status_code == BYTEHOOK_STATUS_CODE_IGNORE) {
        return;
    }
    HLOGE("ByteHook hook failed: caller=%s sym=%s status=%d",
          caller_path_name ? caller_path_name : "<null>",
          sym_name ? sym_name : "<null>",
          status_code);
    if (status_code == BYTEHOOK_STATUS_CODE_INITERR_DLMTR ||
        (status_code >= BYTEHOOK_STATUS_CODE_UNINIT && status_code <= BYTEHOOK_STATUS_CODE_INITERR_DLMTR) ||
        status_code == BYTEHOOK_STATUS_CODE_INITERR_CFI ||
        status_code == BYTEHOOK_STATUS_CODE_INITERR_SAFE ||
        status_code == BYTEHOOK_STATUS_CODE_INITERR_HUB) {
        int expected = 0;
        g_hook_init_err.compare_exchange_strong(expected, status_code, std::memory_order_acq_rel);
    }
}

bool InstallHooksOnce() {
    if (g_hooks_installed.load(std::memory_order_acquire)) return true;

    int rc = bytehook_init(BYTEHOOK_MODE_AUTOMATIC, false);
    if (rc != BYTEHOOK_STATUS_CODE_OK) {
        HLOGE("bytehook_init failed: %d", rc);
        return false;
    }
    g_hook_init_err.store(0, std::memory_order_release);

    struct HookSpec {
        const char *sym;
        void *fn;
    };
    const HookSpec specs[] = {
            {"stat", reinterpret_cast<void *>(&HookStat)},
            {"lstat", reinterpret_cast<void *>(&HookLstat)},
            {"fstatat", reinterpret_cast<void *>(&HookFstatat)},
            {"access", reinterpret_cast<void *>(&HookAccess)},
            {"faccessat", reinterpret_cast<void *>(&HookFaccessat)},
            {"realpath", reinterpret_cast<void *>(&HookRealpath)},
            {"readlink", reinterpret_cast<void *>(&HookReadlink)},
            {"opendir", reinterpret_cast<void *>(&HookOpendir)},
            {"fdopendir", reinterpret_cast<void *>(&HookFdopendir)},
            {"readdir", reinterpret_cast<void *>(&HookReaddir)},
            {"closedir", reinterpret_cast<void *>(&HookClosedir)},
            {"fopen", reinterpret_cast<void *>(&HookFopen)},
            {"fopen64", reinterpret_cast<void *>(&HookFopen)},
            {"fdopen", reinterpret_cast<void *>(&HookFdopen)},
            {"open", reinterpret_cast<void *>(&HookOpen)},
            {"open64", reinterpret_cast<void *>(&HookOpen)},
            {"__open_2", reinterpret_cast<void *>(&HookOpen2)},
            {"openat", reinterpret_cast<void *>(&HookOpenat)},
            {"openat64", reinterpret_cast<void *>(&HookOpenat)},
            {"__openat_2", reinterpret_cast<void *>(&HookOpenat2)},
            {"read", reinterpret_cast<void *>(&HookRead)},
            {"__read_chk", reinterpret_cast<void *>(&HookReadChk)},
            {"pread", reinterpret_cast<void *>(&HookPread)},
            {"pread64", reinterpret_cast<void *>(&HookPread)},
            {"lseek", reinterpret_cast<void *>(&HookLseek)},
            {"lseek64", reinterpret_cast<void *>(&HookLseek)},
            {"fstat", reinterpret_cast<void *>(&HookFstat)},
            {"mmap", reinterpret_cast<void *>(&HookMmap)},
            {"mmap64", reinterpret_cast<void *>(&HookMmap)},
            {"munmap", reinterpret_cast<void *>(&HookMunmap)},
            {"close", reinterpret_cast<void *>(&HookClose)},
            {"dup", reinterpret_cast<void *>(&HookDup)},
            {"dup2", reinterpret_cast<void *>(&HookDup2)},
            {"dup3", reinterpret_cast<void *>(&HookDup3)},
            {"fcntl", reinterpret_cast<void *>(&HookFcntl)},
            {"mkdir", reinterpret_cast<void *>(&HookMkdir)},
            {"rename", reinterpret_cast<void *>(&HookRename)},
            {"remove", reinterpret_cast<void *>(&HookRemove)},
            {"unlink", reinterpret_cast<void *>(&HookUnlink)},
            {"unlinkat", reinterpret_cast<void *>(&HookUnlinkat)},
    };

    g_stubs.reserve(sizeof(specs) / sizeof(specs[0]));
    for (const auto &s : specs) {
        bytehook_stub_t stub = bytehook_hook_partial(
                IsTargetCaller, nullptr, nullptr, s.sym, s.fn, OnByteHookResult, nullptr);
        if (!stub || g_hook_init_err.load(std::memory_order_acquire) != 0) {
            const int init_err = g_hook_init_err.load(std::memory_order_acquire);
            HLOGE("bytehook_hook_partial failed for symbol=%s stub=%p init_err=%d",
                  s.sym, stub, init_err);
            if (stub) {
                bytehook_unhook(stub);
            }
            for (bytehook_stub_t installed : g_stubs) {
                bytehook_unhook(installed);
            }
            g_stubs.clear();
            return false;
        }
        g_stubs.push_back(stub);
    }

    g_hooks_installed.store(true, std::memory_order_release);
    HLOGI("Installed %zu ByteHook FS hooks on MaaCore library group",
          sizeof(specs) / sizeof(specs[0]));
    return true;
}

} // namespace

bool InitVfs(int base_apk_fd,
             uint64_t base_pack_offset,
             uint64_t base_pack_size,
             const std::string &overlay_pack_path,
             const std::string &debug_dir,
             const std::string &cache_dir) {
    std::lock_guard lock(g_init_mu);
    auto base = PackArchive::OpenFromFd(base_apk_fd, base_pack_offset, base_pack_size);
    if (!base) {
        HLOGE("InitVfs failed: cannot open base pack fd=%d off=%llu sz=%llu",
              base_apk_fd,
              static_cast<unsigned long long>(base_pack_offset),
              static_cast<unsigned long long>(base_pack_size));
        return false;
    }
    std::shared_ptr<PackArchive> upper;
    if (!overlay_pack_path.empty()) {
        upper = PackArchive::OpenFile(overlay_pack_path);
        if (!upper) {
            HLOGW("InitVfs: overlay pack unavailable (%s), continuing with base only",
                  overlay_pack_path.c_str());
        }
    }
    g_overlay.SetArchives(std::move(base), std::move(upper));
    g_mounts.Configure(debug_dir, cache_dir, &g_overlay);
    return InstallHooksOnce();
}

} // namespace maavfs
