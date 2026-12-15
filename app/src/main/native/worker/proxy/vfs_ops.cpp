#include "vfs_ops.h"

#include "vfs_fd.h"
#include "vfs_table.h"

#include <cerrno>
#include <climits>
#include <cstdlib>
#include <cstring>
#include <fcntl.h>
#include <unistd.h>

namespace maameow::vfs::ops {

namespace {

bool IsWriteFlags(int flags) {
    const int acc = flags & O_ACCMODE;
    return acc == O_WRONLY || acc == O_RDWR || (flags & (O_CREAT | O_TRUNC | O_APPEND)) != 0;
}

bool IsWriteMode(const char *mode) {
    return mode && std::strpbrk(mode, "wa+") != nullptr;
}

template<typename T>
T Fail(int err, T ret) {
    errno = err;
    return ret;
}

std::vector<maavfs::DirListItem> Children(const Route &r) {
    std::vector<maavfs::DirListItem> items;
    items.reserve(r.children->size());
    for (const auto &[name, is_dir]: *r.children) items.push_back({name, is_dir});
    return items;
}

bool PackIsDir(const Route &r) {
    return r.rel.empty() || r.pack->overlay.ExistsDir(r.rel);
}

// 只读层上的条目是否存在
bool Exists(const Route &r) {
    switch (r.kind) {
        case RouteKind::kDir:
        case RouteKind::kFile:
            return true;
        case RouteKind::kPack:
            return PackIsDir(r) || r.pack->overlay.LookupFile(r.rel).found;
        case RouteKind::kFixed:
            return fixed::Fd(r.fixed) >= 0;
        default:
            return false;
    }
}

int ReadOnlyError(const Route &r) {
    return r.kind == RouteKind::kNotFound ? ENOENT : EROFS;
}

int DupFixed(fixed::Target t, bool cloexec) {
    const int fd = fixed::Fd(t);
    if (fd < 0) return Fail(ENOENT, -1);
    return fcntl(fd, cloexec ? F_DUPFD_CLOEXEC : F_DUPFD, 0);
}

// LOCAL 换成真实路径，非 /maa_vfs 原样；只读层返回 nullptr
const char *RealOf(const Route &r, const char *raw) {
    if (r.kind == RouteKind::kLocal) return r.rel.c_str();
    if (r.kind == RouteKind::kPassthrough) return raw;
    return nullptr;
}

} // namespace

int Open(const char *path, int flags, mode_t mode) {
    const Route r = Resolve(path);
    switch (r.kind) {
        case RouteKind::kLocal:
            return open(r.rel.c_str(), flags, mode);
        case RouteKind::kFixed: {
            const int fd = DupFixed(r.fixed, flags & O_CLOEXEC);
            if (fd >= 0 && (flags & O_TRUNC)) (void) ftruncate(fd, 0);
            return fd;
        }
        case RouteKind::kFile: {
            if (IsWriteFlags(flags)) return Fail(EROFS, -1);
            if (flags & O_DIRECTORY) return Fail(ENOTDIR, -1);
            auto st = MakeStored(r.file.src, r.file.src->fd, 0, r.file.size);
            AttachOnnxDiag(*st, r.norm, false, nullptr);
            return OpenVfd(std::move(st), flags);
        }
        case RouteKind::kDir:
            if (IsWriteFlags(flags)) return Fail(EROFS, -1);
            return OpenVfd(MakeDir(Children(r)), flags);
        case RouteKind::kPack: {
            if (IsWriteFlags(flags)) return Fail(EROFS, -1);
            std::vector<maavfs::DirListItem> items;
            if (r.pack->overlay.ListDir(r.rel, items)) return OpenVfd(MakeDir(std::move(items)), flags);
            const auto f = r.pack->overlay.LookupFile(r.rel);
            if (!f.found) return Fail(ENOENT, -1);
            if (flags & O_DIRECTORY) return Fail(ENOTDIR, -1);
            auto st = MakeFromPack(f);
            if (!st) {
                LogOnnxOpenFailed(r.rel, false, f);
                return -1;
            }
            AttachOnnxDiag(*st, r.rel, false, &f);
            return OpenVfd(std::move(st), flags);
        }
        default:
            return Fail(ENOENT, -1);
    }
}

FILE *Fopen(const char *path, const char *mode) {
    const Route r = Resolve(path);
    const bool write = IsWriteMode(mode);
    switch (r.kind) {
        case RouteKind::kLocal:
            return fopen(r.rel.c_str(), mode);
        case RouteKind::kFixed: {
            const int fd = DupFixed(r.fixed, true);
            if (fd < 0) return nullptr;
            if (mode && std::strchr(mode, 'w')) (void) ftruncate(fd, 0);
            FILE *fp = fdopen(fd, mode);
            if (!fp) close(fd);
            return fp;
        }
        case RouteKind::kFile: {
            if (write) return Fail<FILE *>(EROFS, nullptr);
            auto st = MakeStored(r.file.src, r.file.src->fd, 0, r.file.size);
            AttachOnnxDiag(*st, r.norm, true, nullptr);
            return OpenVfdStream(std::move(st));
        }
        case RouteKind::kPack: {
            if (write) return Fail<FILE *>(EROFS, nullptr);
            const auto f = r.pack->overlay.LookupFile(r.rel);
            if (!f.found) return Fail<FILE *>(PackIsDir(r) ? EISDIR : ENOENT, nullptr);
            auto st = MakeFromPack(f);
            if (!st) {
                LogOnnxOpenFailed(r.rel, true, f);
                return nullptr;
            }
            AttachOnnxDiag(*st, r.rel, true, &f);
            return OpenVfdStream(std::move(st));
        }
        case RouteKind::kDir:
            return Fail<FILE *>(write ? EROFS : EISDIR, nullptr);
        default:
            return Fail<FILE *>(ENOENT, nullptr);
    }
}

int Stat(const char *path, struct stat *st, bool nofollow) {
    const Route r = Resolve(path);
    switch (r.kind) {
        case RouteKind::kLocal:
            return nofollow ? lstat(r.rel.c_str(), st) : stat(r.rel.c_str(), st);
        case RouteKind::kFixed: {
            const int fd = fixed::Fd(r.fixed);
            return fd < 0 ? Fail(ENOENT, -1) : fstat(fd, st);
        }
        case RouteKind::kFile:
            FillStatFile(st, r.file.size);
            return 0;
        case RouteKind::kDir:
            FillStatDir(st);
            return 0;
        case RouteKind::kPack: {
            if (PackIsDir(r)) {
                FillStatDir(st);
                return 0;
            }
            const auto f = r.pack->overlay.LookupFile(r.rel);
            if (!f.found) return Fail(ENOENT, -1);
            FillStatFile(st, f.entry.raw_size);
            return 0;
        }
        default:
            return Fail(ENOENT, -1);
    }
}

int Access(const char *path, int mode) {
    const Route r = Resolve(path);
    if (r.kind == RouteKind::kLocal) return access(r.rel.c_str(), mode);
    if (!Exists(r)) return Fail(ENOENT, -1);
    if ((mode & W_OK) && r.kind != RouteKind::kFixed) return Fail(EROFS, -1);
    return 0;
}

char *Realpath(const char *path, char *resolved) {
    const Route r = Resolve(path);
    std::string out;
    if (r.kind == RouteKind::kLocal) {
        char buf[PATH_MAX];
        if (!realpath(r.rel.c_str(), buf)) return nullptr;
        // 真实路径换回虚拟路径，MaaCore 看到的路径里不出现 worker 本地目录
        const std::string_view real(buf);
        const std::string &root = r.local->canonical;
        if (real == root) {
            out = r.local->vpath;
        } else if (real.size() > root.size() && real.compare(0, root.size(), root) == 0 &&
                   real[root.size()] == '/') {
            out = r.local->vpath;
            out.append(real.substr(root.size()));
        } else {
            out.assign(real);
        }
    } else {
        if (!Exists(r)) return Fail<char *>(ENOENT, nullptr);
        out = r.norm;
    }
    if (out.size() >= PATH_MAX) return Fail<char *>(ENAMETOOLONG, nullptr);
    char *dst = resolved ? resolved : static_cast<char *>(std::malloc(PATH_MAX));
    if (!dst) return Fail<char *>(ENOMEM, nullptr);
    std::memcpy(dst, out.c_str(), out.size() + 1);
    return dst;
}

ssize_t Readlink(const char *path, char *buf, size_t size) {
    const Route r = Resolve(path);
    if (r.kind == RouteKind::kLocal) return readlink(r.rel.c_str(), buf, size);
    return Fail<ssize_t>(Exists(r) ? EINVAL : ENOENT, -1);
}

DIR *Opendir(const char *path) {
    const Route r = Resolve(path);
    switch (r.kind) {
        case RouteKind::kLocal:
            return opendir(r.rel.c_str());
        case RouteKind::kDir:
            return OpenVirtualDir(Children(r));
        case RouteKind::kPack: {
            std::vector<maavfs::DirListItem> items;
            if (r.pack->overlay.ListDir(r.rel, items)) return OpenVirtualDir(std::move(items));
            return Fail<DIR *>(r.pack->overlay.LookupFile(r.rel).found ? ENOTDIR : ENOENT, nullptr);
        }
        case RouteKind::kFile:
        case RouteKind::kFixed:
            return Fail<DIR *>(ENOTDIR, nullptr);
        default:
            return Fail<DIR *>(ENOENT, nullptr);
    }
}

int Mkdir(const char *path, mode_t mode) {
    const Route r = Resolve(path);
    if (r.kind == RouteKind::kLocal) return mkdir(r.rel.c_str(), mode);
    return Fail(Exists(r) ? EEXIST : EROFS, -1);
}

int Rename(const char *from, const char *to) {
    const Route a = Resolve(from);
    const Route b = Resolve(to);
    if (a.kind == RouteKind::kFixed && a.fixed == fixed::kAsstCurrent &&
        b.kind == RouteKind::kFixed && b.fixed == fixed::kAsstBak) {
        return fixed::RotateAsst();
    }
    const char *ra = RealOf(a, from);
    const char *rb = RealOf(b, to);
    if (ra && rb) return rename(ra, rb);
    return Fail(a.kind == RouteKind::kNotFound ? ENOENT : EROFS, -1);
}

int Remove(const char *path) {
    const Route r = Resolve(path);
    if (r.kind == RouteKind::kLocal) return remove(r.rel.c_str());
    return Fail(r.kind == RouteKind::kFixed ? EPERM : ReadOnlyError(r), -1);
}

int Unlink(const char *path) {
    const Route r = Resolve(path);
    if (r.kind == RouteKind::kLocal) return unlink(r.rel.c_str());
    return Fail(r.kind == RouteKind::kFixed ? EPERM : ReadOnlyError(r), -1);
}

int Rmdir(const char *path) {
    const Route r = Resolve(path);
    if (r.kind == RouteKind::kLocal) return rmdir(r.rel.c_str());
    return Fail(ReadOnlyError(r), -1);
}

int Unlinkat(const char *path, int flags) {
    const Route r = Resolve(path);
    if (r.kind == RouteKind::kLocal) return unlinkat(AT_FDCWD, r.rel.c_str(), flags);
    return Fail(r.kind == RouteKind::kFixed ? EPERM : ReadOnlyError(r), -1);
}

int Truncate(const char *path, off_t length) {
    const Route r = Resolve(path);
    if (r.kind == RouteKind::kLocal) return truncate(r.rel.c_str(), length);
    if (r.kind == RouteKind::kFixed) {
        const int fd = fixed::Fd(r.fixed);
        return fd < 0 ? Fail(ENOENT, -1) : ftruncate(fd, length);
    }
    return Fail(ReadOnlyError(r), -1);
}

int Utimensat(const char *path, const struct timespec times[2], int flags) {
    const Route r = Resolve(path);
    if (r.kind == RouteKind::kLocal) return utimensat(AT_FDCWD, r.rel.c_str(), times, flags);
    if (r.kind == RouteKind::kFixed) {
        const int fd = fixed::Fd(r.fixed);
        return fd < 0 ? Fail(ENOENT, -1) : futimens(fd, times);
    }
    return Fail(ReadOnlyError(r), -1);
}

int Fchmodat(const char *path, mode_t mode, int flags) {
    const Route r = Resolve(path);
    if (r.kind == RouteKind::kLocal) return fchmodat(AT_FDCWD, r.rel.c_str(), mode, flags);
    if (r.kind == RouteKind::kFixed) return fixed::Fd(r.fixed) < 0 ? Fail(ENOENT, -1) : 0;
    return Fail(ReadOnlyError(r), -1);
}

int Statvfs(const char *path, struct statvfs *buf) {
    const Route r = Resolve(path);
    if (r.kind == RouteKind::kLocal) return statvfs(r.rel.c_str(), buf);
    if (!Exists(r)) return Fail(ENOENT, -1);
    if (statvfs("/", buf) != 0) return -1;
    if (r.kind != RouteKind::kFixed) buf->f_flag |= ST_RDONLY;
    return 0;
}

long Pathconf(const char *path, int name) {
    const Route r = Resolve(path);
    if (r.kind == RouteKind::kLocal) return pathconf(r.rel.c_str(), name);
    if (!Exists(r)) return Fail(ENOENT, -1L);
    return pathconf("/", name);
}

int Symlink(const char *target, const char *linkpath) {
    const Route l = Resolve(linkpath);
    if (l.kind != RouteKind::kLocal) return Fail(ReadOnlyError(l), -1);
    const Route t = Resolve(target);
    return symlink(t.kind == RouteKind::kLocal ? t.rel.c_str() : target, l.rel.c_str());
}

int Link(const char *from, const char *to) {
    const Route a = Resolve(from);
    const Route b = Resolve(to);
    const char *ra = RealOf(a, from);
    const char *rb = RealOf(b, to);
    if (ra && rb) return link(ra, rb);
    return Fail(a.kind == RouteKind::kNotFound ? ENOENT : EROFS, -1);
}

} // namespace maameow::vfs::ops
