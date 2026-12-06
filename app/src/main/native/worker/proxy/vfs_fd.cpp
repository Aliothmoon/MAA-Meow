#include "vfs_fd.h"

#include <algorithm>
#include <atomic>
#include <cerrno>
#include <cstring>
#include <fcntl.h>
#include <sys/mman.h>
#include <unistd.h>
#include <unordered_map>
#include <unordered_set>

namespace maameow::vfs {

namespace {

std::mutex g_vfd_mu;
std::unordered_map<int, std::shared_ptr<VirtualFd>> g_vfds;
std::atomic<uint32_t> g_vfd_count{0};

struct VirtualDir {
    std::vector<maavfs::DirListItem> items;
    int owned_fd = -1;
    size_t cursor = 0;
    struct dirent current{};
};

std::mutex g_dir_mu;
std::unordered_set<VirtualDir *> g_dirs;
std::atomic<uint32_t> g_dir_count{0};

struct MmapFixup {
    void *real_base;
    size_t real_len;
};

std::mutex g_mmap_mu;
std::unordered_map<void *, MmapFixup> g_fixups;
std::atomic<uint32_t> g_fixup_count{0};

ssize_t PreadFull(int fd, void *buf, size_t count, off64_t offset) {
    auto *p = static_cast<uint8_t *>(buf);
    size_t done = 0;
    while (done < count) {
        const ssize_t n = pread64(fd, p + done, count - done, offset + static_cast<off64_t>(done));
        if (n < 0) {
            if (errno == EINTR) continue;
            return -1;
        }
        if (n == 0) break;
        done += static_cast<size_t>(n);
    }
    return static_cast<ssize_t>(done);
}

ssize_t PreadEintr(int fd, void *buf, size_t count, off64_t offset) {
    ssize_t n;
    do {
        n = pread64(fd, buf, count, offset);
    } while (n < 0 && errno == EINTR);
    return n;
}

bool SeekPos(int64_t cur, int64_t size, int64_t offset, int whence, int64_t *out) {
    int64_t base;
    switch (whence) {
        case SEEK_SET:
            base = 0;
            break;
        case SEEK_CUR:
            base = cur;
            break;
        case SEEK_END:
            base = size;
            break;
        default:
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

ssize_t ReadAt(VirtualFd &st, void *buf, size_t count, uint64_t off) {
    if (off >= st.size) return 0;
    const uint64_t remain = st.size - off;
    const size_t n = count < remain ? count : static_cast<size_t>(remain);
    if (n == 0) return 0;
    if (st.kind == VfdKind::kMem) {
        std::memcpy(buf, st.mem->data() + off, n);
        return static_cast<ssize_t>(n);
    }
    return PreadEintr(st.src_fd, buf, n, static_cast<off64_t>(st.abs_offset + off));
}

// 私有匿名页 + 拷贝：ashmem 的 MAP_PRIVATE 在部分机型读全 0，底层 fd 不允许 mmap 时也走这里
void *CopyMap(VirtualFd &st, void *addr, size_t length, int prot, int flags, uint64_t off) {
    int fixed_bits = flags & MAP_FIXED;
#ifdef MAP_FIXED_NOREPLACE
    fixed_bits |= flags & MAP_FIXED_NOREPLACE;
#endif
    void *p = mmap64(addr, length, PROT_READ | PROT_WRITE, MAP_PRIVATE | MAP_ANONYMOUS | fixed_bits, -1, 0);
    if (p == MAP_FAILED) return MAP_FAILED;
    const uint64_t avail = st.size > off ? st.size - off : 0;
    const size_t copy = static_cast<size_t>(std::min<uint64_t>(length, avail));
    if (st.kind == VfdKind::kMem) {
        std::memcpy(p, st.mem->data() + off, copy);
    } else if (PreadFull(st.src_fd, p, copy, static_cast<off64_t>(st.abs_offset + off)) !=
               static_cast<ssize_t>(copy)) {
        const int e = errno ? errno : EIO;
        munmap(p, length);
        errno = e;
        return MAP_FAILED;
    }
    if (mprotect(p, length, prot) != 0) {
        const int e = errno;
        munmap(p, length);
        errno = e;
        return MAP_FAILED;
    }
    return p;
}

int OpenPlaceholder(int flags) {
    return open("/dev/null", O_RDONLY | ((flags & O_CLOEXEC) ? O_CLOEXEC : 0));
}

struct StreamCookie {
    std::shared_ptr<VirtualFd> st;
    int fd; // -1 表示纯流
};

int CookieRead(void *cookie, char *buf, int len) {
    if (len <= 0) return 0;
    const ssize_t n = VfdRead(*static_cast<StreamCookie *>(cookie)->st, buf, static_cast<size_t>(len));
    return n < 0 ? -1 : static_cast<int>(n);
}

fpos64_t CookieSeek(void *cookie, fpos64_t offset, int whence) {
    return VfdLseek(*static_cast<StreamCookie *>(cookie)->st, offset, whence);
}

int CookieClose(void *cookie) {
    auto *c = static_cast<StreamCookie *>(cookie);
    const int fd = c->fd;
    delete c;
    if (fd < 0) return 0;
    UnregisterVfd(fd);
    return close(fd);
}

FILE *MakeStream(std::shared_ptr<VirtualFd> st, int fd) {
    auto *cookie = new StreamCookie{std::move(st), fd};
    FILE *fp = funopen64(cookie, CookieRead, nullptr, CookieSeek, CookieClose);
    if (!fp) {
        delete cookie;
        errno = ENOMEM;
    }
    return fp;
}

} // namespace

std::shared_ptr<VirtualFd> MakeStored(std::shared_ptr<const void> keep, int src_fd,
                                      uint64_t abs_offset, uint64_t size) {
    auto st = std::make_shared<VirtualFd>();
    st->kind = VfdKind::kStored;
    st->keep = std::move(keep);
    st->src_fd = src_fd;
    st->abs_offset = abs_offset;
    st->size = size;
    return st;
}

std::shared_ptr<VirtualFd> MakeFromPack(const maavfs::OverlayFileResult &res) {
    if (res.entry.codec == maavfs::kPackCodecStored) {
        return MakeStored(res.archive, res.archive->Fd(), res.archive->AbsoluteDataOffset(res.entry),
                          res.entry.raw_size);
    }
    auto data = std::make_shared<std::vector<uint8_t>>();
    if (!res.archive->ReadFileAlloc(res.entry, *data)) {
        errno = EIO;
        return nullptr;
    }
    auto st = std::make_shared<VirtualFd>();
    st->kind = VfdKind::kMem;
    st->size = data->size();
    st->mem = std::move(data);
    return st;
}

std::shared_ptr<VirtualFd> MakeDir(std::vector<maavfs::DirListItem> items) {
    auto st = std::make_shared<VirtualFd>();
    st->kind = VfdKind::kDir;
    st->dir_items = std::move(items);
    return st;
}

int OpenVfd(std::shared_ptr<VirtualFd> st, int flags) {
    const int fd = OpenPlaceholder(flags);
    if (fd >= 0) RegisterVfd(fd, std::move(st));
    return fd;
}

FILE *OpenVfdStream(std::shared_ptr<VirtualFd> st) {
    return MakeStream(std::move(st), -1);
}

FILE *FdopenVfd(int fd, std::shared_ptr<VirtualFd> st) {
    return MakeStream(std::move(st), fd);
}

std::shared_ptr<VirtualFd> LookupVfd(int fd) {
    if (fd < 0 || g_vfd_count.load(std::memory_order_acquire) == 0) return nullptr;
    std::lock_guard lock(g_vfd_mu);
    auto it = g_vfds.find(fd);
    return it != g_vfds.end() ? it->second : nullptr;
}

void RegisterVfd(int fd, std::shared_ptr<VirtualFd> st) {
    std::lock_guard lock(g_vfd_mu);
    if (g_vfds.insert_or_assign(fd, std::move(st)).second) {
        g_vfd_count.fetch_add(1, std::memory_order_release);
    }
}

bool UnregisterVfd(int fd) {
    if (fd < 0 || g_vfd_count.load(std::memory_order_acquire) == 0) return false;
    std::lock_guard lock(g_vfd_mu);
    if (g_vfds.erase(fd) == 0) return false;
    g_vfd_count.fetch_sub(1, std::memory_order_release);
    return true;
}

ssize_t VfdRead(VirtualFd &st, void *buf, size_t count) {
    if (st.kind == VfdKind::kDir) {
        errno = EISDIR;
        return -1;
    }
    std::lock_guard lock(st.mu);
    const ssize_t n = ReadAt(st, buf, count, st.pos);
    if (n > 0) st.pos += static_cast<uint64_t>(n);
    return n;
}

ssize_t VfdPread(VirtualFd &st, void *buf, size_t count, off64_t offset) {
    if (st.kind == VfdKind::kDir) {
        errno = EISDIR;
        return -1;
    }
    if (offset < 0) {
        errno = EINVAL;
        return -1;
    }
    return ReadAt(st, buf, count, static_cast<uint64_t>(offset));
}

off64_t VfdLseek(VirtualFd &st, off64_t offset, int whence) {
    if (st.kind == VfdKind::kDir) {
        errno = EISDIR;
        return -1;
    }
    std::lock_guard lock(st.mu);
    int64_t next = 0;
    if (!SeekPos(static_cast<int64_t>(st.pos), static_cast<int64_t>(st.size), offset, whence, &next)) {
        return -1;
    }
    st.pos = static_cast<uint64_t>(next);
    return next;
}

void VfdFstat(const VirtualFd &st, struct stat *out) {
    if (st.kind == VfdKind::kDir) FillStatDir(out);
    else FillStatFile(out, st.size);
}

void *VfdMmap(VirtualFd &st, void *addr, size_t length, int prot, int flags, off64_t offset) {
    if (st.kind == VfdKind::kDir) {
        errno = ENODEV;
        return MAP_FAILED;
    }
    if ((prot & PROT_WRITE) && (flags & MAP_SHARED)) {
        errno = EACCES;
        return MAP_FAILED;
    }
    const long ps_raw = sysconf(_SC_PAGESIZE);
    const uint64_t page = ps_raw > 0 ? static_cast<uint64_t>(ps_raw) : 4096u;
    if (offset < 0 || length == 0 || (static_cast<uint64_t>(offset) & (page - 1)) != 0 ||
        st.size == 0 || static_cast<uint64_t>(offset) >= st.size) {
        errno = EINVAL;
        return MAP_FAILED;
    }
    const uint64_t off = static_cast<uint64_t>(offset);
    const uint64_t max_end = (st.size + page - 1) & ~(page - 1);
    if (static_cast<uint64_t>(length) > max_end - off) {
        errno = EINVAL;
        return MAP_FAILED;
    }
    if (st.kind == VfdKind::kMem) return CopyMap(st, addr, length, prot, flags, off);

    const uint64_t abs = st.abs_offset + off;
    if ((abs & (page - 1)) == 0) {
        // 页对齐：直接映射底层文件，零拷贝
        void *p = mmap64(addr, length, prot, flags, st.src_fd, static_cast<off64_t>(abs));
        if (p == MAP_FAILED && errno == EACCES) return CopyMap(st, addr, length, prot, flags, off);
        return p;
    }
    int fixed_mask = MAP_FIXED;
#ifdef MAP_FIXED_NOREPLACE
    fixed_mask |= MAP_FIXED_NOREPLACE;
#endif
    if (flags & fixed_mask) return CopyMap(st, addr, length, prot, flags, off);

    // 非页对齐：向下取整映射，munmap 时还原
    const uint64_t aligned = abs & ~(page - 1);
    const size_t delta = static_cast<size_t>(abs - aligned);
    if (length > SIZE_MAX - delta) {
        errno = EINVAL;
        return MAP_FAILED;
    }
    const size_t mapped_len = length + delta;
    void *base = mmap64(nullptr, mapped_len, prot, flags, st.src_fd, static_cast<off64_t>(aligned));
    if (base == MAP_FAILED) {
        if (errno == EACCES) return CopyMap(st, addr, length, prot, flags, off);
        return MAP_FAILED;
    }
    void *user = static_cast<uint8_t *>(base) + delta;
    std::lock_guard lock(g_mmap_mu);
    if (g_fixups.insert_or_assign(user, MmapFixup{base, mapped_len}).second) {
        g_fixup_count.fetch_add(1, std::memory_order_release);
    }
    return user;
}

bool UnmapFixup(void *addr, int *rc) {
    if (!addr || g_fixup_count.load(std::memory_order_acquire) == 0) return false;
    MmapFixup fix{};
    {
        std::lock_guard lock(g_mmap_mu);
        auto it = g_fixups.find(addr);
        if (it == g_fixups.end()) return false;
        fix = it->second;
        g_fixups.erase(it);
        g_fixup_count.fetch_sub(1, std::memory_order_release);
    }
    *rc = munmap(fix.real_base, fix.real_len);
    return true;
}

DIR *OpenVirtualDir(std::vector<maavfs::DirListItem> items, int owned_fd) {
    auto *d = new VirtualDir{std::move(items), owned_fd};
    std::lock_guard lock(g_dir_mu);
    g_dirs.insert(d);
    g_dir_count.fetch_add(1, std::memory_order_release);
    return reinterpret_cast<DIR *>(d);
}

bool IsVirtualDir(DIR *dir) {
    if (!dir || g_dir_count.load(std::memory_order_acquire) == 0) return false;
    std::lock_guard lock(g_dir_mu);
    return g_dirs.count(reinterpret_cast<VirtualDir *>(dir)) != 0;
}

struct dirent *ReadVirtualDir(DIR *dir) {
    auto *d = reinterpret_cast<VirtualDir *>(dir);
    if (d->cursor >= d->items.size()) return nullptr;
    const auto &item = d->items[d->cursor++];
    std::memset(&d->current, 0, sizeof(d->current));
    d->current.d_ino = static_cast<ino_t>(d->cursor);
    d->current.d_off = static_cast<off_t>(d->cursor);
    d->current.d_reclen = sizeof(d->current);
    d->current.d_type = item.is_dir ? DT_DIR : DT_REG;
    const size_t n = std::min(item.name.size(), sizeof(d->current.d_name) - 1);
    std::memcpy(d->current.d_name, item.name.data(), n);
    return &d->current;
}

bool CloseVirtualDir(DIR *dir) {
    if (!dir || g_dir_count.load(std::memory_order_acquire) == 0) return false;
    auto *d = reinterpret_cast<VirtualDir *>(dir);
    {
        std::lock_guard lock(g_dir_mu);
        if (g_dirs.erase(d) == 0) return false;
        g_dir_count.fetch_sub(1, std::memory_order_release);
    }
    if (d->owned_fd >= 0) {
        UnregisterVfd(d->owned_fd);
        close(d->owned_fd);
    }
    delete d;
    return true;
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

} // namespace maameow::vfs
