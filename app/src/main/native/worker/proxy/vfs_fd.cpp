#include "vfs_fd.h"

#include <algorithm>
#include <android/log.h>
#include <atomic>
#include <cctype>
#include <cerrno>
#include <cinttypes>
#include <climits>
#include <cstdio>
#include <cstring>
#include <fcntl.h>
#include <string>
#include <sys/mman.h>
#include <unistd.h>
#include <unordered_map>
#include <unordered_set>
#include <utility>
#include <zlib.h>

namespace maameow::vfs {

struct OnnxDiag {
    std::string name;
    const char *source = "unknown";
    bool via_fopen = false;
    uint32_t codec = 0;
    uint32_t entry_flags = 0;
    bool has_expected_crc = false;
    uint32_t expected_crc = 0;
    uint64_t pack_base_offset = 0;
    uint64_t entry_offset = 0;

    std::mutex mu;
    uint64_t read_calls = 0;
    uint64_t pread_calls = 0;
    uint64_t seek_calls = 0;
    uint64_t bytes_read = 0;
    uint64_t max_end_off = 0;
    uint64_t seq_pos = 0;
    uint32_t seq_crc = static_cast<uint32_t>(crc32(0L, Z_NULL, 0));
    uint32_t short_reads = 0;
    uint32_t io_errors = 0;
    uint32_t premature_eof = 0;
    int last_errno = 0;
    uint8_t head[16] = {};
    uint16_t head_mask = 0;

    struct MmapRecord {
        const char *mode = "none";
        uint64_t off = 0;
        uint64_t len = 0;
        bool has_crc = false;
        uint32_t crc = 0;
        uint8_t head[16] = {};
        size_t head_len = 0;
    };

    uint32_t mmap_calls = 0;
    uint32_t mmap_errors = 0;
    MmapRecord last_mmap{};
    bool has_full_mmap = false;
    MmapRecord full_mmap{};
};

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

constexpr const char *kVfsLogTag = "MaaWorkerVfs";
std::atomic<uint32_t> g_io_warn_count{0};
std::mutex g_onnx_ok_mu;
std::unordered_set<std::string> g_onnx_ok_logged;

uint64_t PageSize() {
    const long ps = sysconf(_SC_PAGESIZE);
    return ps > 0 ? static_cast<uint64_t>(ps) : 4096u;
}

const char *PackSource(const maavfs::OverlayFileResult &f) {
    return f.from_upper ? "pack_overlay" : "pack_base";
}

bool ShouldLogIoWarn() {
    const uint32_t n = g_io_warn_count.fetch_add(1, std::memory_order_relaxed) + 1;
    return n <= 16 || (n & (n - 1)) == 0;
}

// 健康加载每个模型只升一次 WARN，最多 16 个，免得占满 WARN 环
bool ShouldLogOnnxOkWarn(const std::string &name, const char *source, uint64_t abs_offset, uint64_t size) {
    char key[192];
    const int n = std::snprintf(key, sizeof(key), "%s|%s|%" PRIu64 "|%" PRIu64,
                                name.c_str(), source ? source : "", abs_offset, size);
    if (n <= 0) return false;
    std::lock_guard lock(g_onnx_ok_mu);
    if (g_onnx_ok_logged.size() >= 16) return false;
    return g_onnx_ok_logged.emplace(key, static_cast<size_t>(std::min<int>(n, sizeof(key) - 1))).second;
}

uint32_t Crc32Step(uint32_t cur, const uint8_t *data, size_t len) {
    return static_cast<uint32_t>(crc32_z(cur, data, len));
}

void FormatHexHead(const uint8_t *data, size_t len, char *out, size_t out_size) {
    if (len == 0 || out_size < 2) {
        if (out_size >= 2) {
            out[0] = '-';
            out[1] = '\0';
        }
        return;
    }
    static constexpr char kHex[] = "0123456789abcdef";
    const size_t max_bytes = std::min(len, (out_size - 1) / 2);
    for (size_t i = 0; i < max_bytes; ++i) {
        out[i * 2] = kHex[(data[i] >> 4) & 0xFu];
        out[i * 2 + 1] = kHex[data[i] & 0xFu];
    }
    out[max_bytes * 2] = '\0';
}

size_t ContiguousHeadLen(uint16_t mask) {
    size_t n = 0;
    while (n < 16 && (mask & (1u << n)) != 0) ++n;
    return n;
}

bool ComputeRawCrc32(const VirtualFd &st, uint32_t *out_crc, uint64_t *out_bytes,
                     uint8_t out_head[16], size_t *out_head_len, int *out_errno) {
    uint32_t c = static_cast<uint32_t>(crc32(0L, Z_NULL, 0));
    *out_bytes = 0;
    *out_head_len = 0;
    *out_errno = 0;
    if (st.kind == VfdKind::kMem) {
        if (!st.mem) return false;
        const size_t total = st.mem->size();
        if (total > 0) {
            c = Crc32Step(c, st.mem->data(), total);
            const size_t h = std::min<size_t>(total, 16);
            std::memcpy(out_head, st.mem->data(), h);
            *out_head_len = h;
        }
        *out_crc = c;
        *out_bytes = total;
        return total == st.size;
    }
    std::vector<uint8_t> buf(64 * 1024);
    uint64_t done = 0;
    while (done < st.size) {
        const size_t want = static_cast<size_t>(std::min<uint64_t>(buf.size(), st.size - done));
        const ssize_t n = PreadEintr(st.src_fd, buf.data(), want,
                                     static_cast<off64_t>(st.abs_offset + done));
        if (n < 0) {
            *out_errno = errno;
            break;
        }
        if (n == 0) break;
        const auto un = static_cast<size_t>(n);
        if (done < 16) {
            const size_t h = std::min<size_t>(16 - static_cast<size_t>(done), un);
            std::memcpy(out_head + done, buf.data(), h);
            *out_head_len = std::max(*out_head_len, static_cast<size_t>(done) + h);
        }
        c = Crc32Step(c, buf.data(), un);
        done += un;
    }
    *out_crc = c;
    *out_bytes = done;
    return *out_errno == 0 && done == st.size;
}

void RecordOnnxRead(VirtualFd &st, bool is_pread, uint64_t off, size_t req,
                    ssize_t got, int err, const void *buf) {
    OnnxDiag *d = st.onnx_diag.get();
    std::lock_guard lock(d->mu);
    if (is_pread) d->pread_calls++;
    else d->read_calls++;
    if (got < 0) {
        d->io_errors++;
        d->last_errno = err;
        return;
    }
    if (got == 0) {
        if (req > 0) d->premature_eof++;
        return;
    }
    const auto ugot = static_cast<uint64_t>(got);
    const auto *bytes = static_cast<const uint8_t *>(buf);
    d->bytes_read += ugot;
    if (static_cast<size_t>(got) < req) d->short_reads++;
    if (off + ugot > d->max_end_off) d->max_end_off = off + ugot;
    if (off < 16) {
        const size_t start = static_cast<size_t>(off);
        const size_t copy = static_cast<size_t>(std::min<uint64_t>(16 - start, ugot));
        std::memcpy(d->head + start, bytes, copy);
        for (size_t i = 0; i < copy; ++i) {
            d->head_mask = static_cast<uint16_t>(d->head_mask | (1u << (start + i)));
        }
    }
    if (off <= d->seq_pos && off + ugot > d->seq_pos) {
        const uint64_t skip = d->seq_pos - off;
        const size_t add = static_cast<size_t>(ugot - skip);
        d->seq_crc = Crc32Step(d->seq_crc, bytes + skip, add);
        d->seq_pos += add;
    }
}

void RecordOnnxMmap(VirtualFd &st, const char *mode, uint64_t off, size_t length,
                    int prot, void *ret, int err) {
    OnnxDiag *d = st.onnx_diag.get();
    OnnxDiag::MmapRecord rec{};
    rec.mode = mode;
    rec.off = off;
    rec.len = length;
    if (ret != MAP_FAILED && (prot & PROT_READ) != 0 && off < st.size) {
        const size_t avail = static_cast<size_t>(std::min<uint64_t>(length, st.size - off));
        const auto *bytes = static_cast<const uint8_t *>(ret);
        rec.crc = Crc32Step(static_cast<uint32_t>(crc32(0L, Z_NULL, 0)), bytes, avail);
        rec.head_len = std::min<size_t>(avail, 16);
        if (rec.head_len > 0) std::memcpy(rec.head, bytes, rec.head_len);
        rec.has_crc = true;
    }
    std::lock_guard lock(d->mu);
    d->mmap_calls++;
    d->last_mmap = rec;
    if (ret == MAP_FAILED) {
        d->mmap_errors++;
        d->last_errno = err;
    } else if (rec.has_crc && off == 0 && length >= st.size) {
        d->has_full_mmap = true;
        d->full_mmap = rec;
    }
}

ssize_t ReadAt(VirtualFd &st, void *buf, size_t count, uint64_t off, bool is_pread) {
    if (off >= st.size) return 0;
    const uint64_t remain = st.size - off;
    const size_t n = count < remain ? count : static_cast<size_t>(remain);
    if (n == 0) return 0;
    if (st.kind == VfdKind::kMem) {
        std::memcpy(buf, st.mem->data() + off, n);
        if (st.onnx_diag) RecordOnnxRead(st, is_pread, off, n, static_cast<ssize_t>(n), 0, buf);
        return static_cast<ssize_t>(n);
    }
    const ssize_t got = PreadEintr(st.src_fd, buf, n, static_cast<off64_t>(st.abs_offset + off));
    const int saved_errno = got < 0 ? errno : 0;
    if (st.onnx_diag) RecordOnnxRead(st, is_pread, off, n, got, saved_errno, buf);
    if (got < 0) {
        if (st.onnx_diag || ShouldLogIoWarn()) {
            __android_log_print(
                ANDROID_LOG_WARN, kVfsLogTag,
                "pread failed src_fd=%d abs=%" PRIu64 " off=%" PRIu64 " req=%zu size=%" PRIu64 " errno=%d",
                st.src_fd, st.abs_offset, off, n, st.size, saved_errno);
        }
        errno = saved_errno;
    } else if (got == 0) {
        if (st.onnx_diag || ShouldLogIoWarn()) {
            __android_log_print(
                ANDROID_LOG_WARN, kVfsLogTag,
                "pread premature eof src_fd=%d abs=%" PRIu64 " off=%" PRIu64 " req=%zu size=%" PRIu64,
                st.src_fd, st.abs_offset, off, n, st.size);
        }
    }
    return got;
}

// 私有匿名页 + 拷贝：ashmem 的 MAP_PRIVATE 在部分机型读全 0，底层 fd 不允许 mmap 时也走这里
void *CopyMap(VirtualFd &st, void *addr, size_t length, int prot, int flags, uint64_t off) {
    int fixed_bits = flags & MAP_FIXED;
#ifdef MAP_FIXED_NOREPLACE
    fixed_bits |= flags & MAP_FIXED_NOREPLACE;
#endif
    void *p = mmap64(addr, length, PROT_READ | PROT_WRITE, MAP_PRIVATE | MAP_ANONYMOUS | fixed_bits, -1, 0);
    if (p == MAP_FAILED) {
        const int e = errno;
        if (st.onnx_diag || ShouldLogIoWarn()) {
            __android_log_print(
                ANDROID_LOG_WARN, kVfsLogTag,
                "CopyMap anon mmap failed len=%zu off=%" PRIu64 " size=%" PRIu64 " errno=%d",
                length, off, st.size, e);
        }
        errno = e;
        return MAP_FAILED;
    }
    const uint64_t avail = st.size > off ? st.size - off : 0;
    const size_t copy = static_cast<size_t>(std::min<uint64_t>(length, avail));
    if (st.kind == VfdKind::kMem) {
        std::memcpy(p, st.mem->data() + off, copy);
    } else {
        errno = 0;
        const ssize_t got = PreadFull(st.src_fd, p, copy, static_cast<off64_t>(st.abs_offset + off));
        if (got != static_cast<ssize_t>(copy)) {
            const int e = errno ? errno : EIO;
            if (st.onnx_diag || ShouldLogIoWarn()) {
                __android_log_print(
                    ANDROID_LOG_WARN, kVfsLogTag,
                    "CopyMap pread short src_fd=%d abs=%" PRIu64 " off=%" PRIu64 " want=%zu got=%zd size=%" PRIu64 " errno=%d",
                    st.src_fd, st.abs_offset, off, copy, got, st.size, e);
            }
            munmap(p, length);
            errno = e;
            return MAP_FAILED;
        }
    }
    if (mprotect(p, length, prot) != 0) {
        const int e = errno;
        if (st.onnx_diag || ShouldLogIoWarn()) {
            __android_log_print(
                ANDROID_LOG_WARN, kVfsLogTag,
                "CopyMap mprotect failed len=%zu prot=0x%x errno=%d", length, prot, e);
        }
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

VirtualFd::VirtualFd() = default;

VirtualFd::~VirtualFd() {
    if (!onnx_diag) return;
    const int saved_errno = errno;
    OnnxDiag &d = *onnx_diag;
    if (d.read_calls + d.pread_calls + d.mmap_calls + d.io_errors + d.mmap_errors == 0) {
        errno = saved_errno;
        return;
    }
    const uint64_t page = PageSize();
    const bool full_seq_read = d.seq_pos == size;
    const bool crc_conflict =
        (d.has_expected_crc && full_seq_read && d.seq_crc != d.expected_crc) ||
        (d.has_expected_crc && d.has_full_mmap && d.full_mmap.crc != d.expected_crc) ||
        (full_seq_read && d.has_full_mmap && d.seq_crc != d.full_mmap.crc);
    const bool complete_ok =
        (full_seq_read || d.has_full_mmap) && !crc_conflict &&
        d.io_errors == 0 && d.premature_eof == 0 && d.mmap_errors == 0;
    const bool need_raw_verify = !complete_ok;

    bool raw_ok = false;
    uint32_t raw_crc = 0;
    uint64_t raw_bytes = 0;
    uint8_t raw_head[16] = {};
    size_t raw_head_len = 0;
    int raw_errno = 0;
    if (need_raw_verify) {
        raw_ok = ComputeRawCrc32(*this, &raw_crc, &raw_bytes, raw_head, &raw_head_len, &raw_errno);
    }

    const bool raw_mismatch = need_raw_verify && d.has_expected_crc && (!raw_ok || raw_crc != d.expected_crc);
    const bool partial_read = (d.read_calls + d.pread_calls > 0) && d.max_end_off < size && !d.has_full_mmap;
    const bool anomaly = d.io_errors > 0 || d.premature_eof > 0 || d.mmap_errors > 0 ||
                         crc_conflict || raw_mismatch || partial_read;

    char head_hex[33];
    FormatHexHead(d.head, ContiguousHeadLen(d.head_mask), head_hex, sizeof(head_hex));

    char extra[320];
    size_t extra_pos = 0;
    extra[0] = '\0';
    if (d.mmap_calls > 0) {
        const OnnxDiag::MmapRecord &mr = d.has_full_mmap ? d.full_mmap : d.last_mmap;
        char mhead_hex[33];
        FormatHexHead(mr.head, mr.head_len, mhead_hex, sizeof(mhead_hex));
        const int w = std::snprintf(
            extra + extra_pos, sizeof(extra) - extra_pos,
            " mmap_crc=%s0x%08x(full=%d,off=%" PRIu64 ",len=%" PRIu64 ",head=%s)",
            mr.has_crc ? "" : "none/", mr.crc, d.has_full_mmap ? 1 : 0, mr.off, mr.len, mhead_hex);
        if (w > 0) extra_pos += std::min<size_t>(static_cast<size_t>(w), sizeof(extra) - 1 - extra_pos);
    }
    if (need_raw_verify && extra_pos < sizeof(extra) - 1) {
        char rhead_hex[33];
        FormatHexHead(raw_head, raw_head_len, rhead_hex, sizeof(rhead_hex));
        std::snprintf(
            extra + extra_pos, sizeof(extra) - extra_pos,
            " raw_crc=0x%08x(ok=%d,got=%" PRIu64 ",errno=%d,head=%s)",
            raw_crc, raw_ok ? 1 : 0, raw_bytes, raw_errno, rhead_hex);
    }

    const int prio = (anomaly || ShouldLogOnnxOkWarn(d.name, d.source, abs_offset, size))
                         ? ANDROID_LOG_WARN
                         : ANDROID_LOG_INFO;
    __android_log_print(
        prio, kVfsLogTag,
        "onnx %s: name=%s src=%s via=%s kind=%s codec=%u flags=0x%x size=%" PRIu64
        " abs=%" PRIu64 "(base=%" PRIu64 "+entry=%" PRIu64 ") mod4k=%" PRIu64 " mod16k=%" PRIu64 " page=%" PRIu64
        " exp_crc=%s0x%08x read=%" PRIu64 "(pread=%" PRIu64 ",seek=%" PRIu64 ",bytes=%" PRIu64 ",max_end=%" PRIu64
        ",seq=%" PRIu64 ",seq_crc=0x%08x) mmap=%u(mode=%s,err=%u) err=%u(eof=%u,short=%u,errno=%d) head=%s%s",
        anomaly ? "ANOMALY" : "ok",
        d.name.c_str(), d.source, d.via_fopen ? "fopen" : "open",
        kind == VfdKind::kMem ? "mem" : "stored",
        d.codec, d.entry_flags, size,
        abs_offset, d.pack_base_offset, d.entry_offset,
        abs_offset % 4096u, abs_offset % 16384u, page,
        d.has_expected_crc ? "" : "none/", d.expected_crc,
        d.read_calls, d.pread_calls, d.seek_calls, d.bytes_read, d.max_end_off,
        d.seq_pos, d.seq_crc,
        d.mmap_calls, d.last_mmap.mode, d.mmap_errors,
        d.io_errors, d.premature_eof, d.short_reads, d.last_errno,
        head_hex, extra);
    errno = saved_errno;
}

bool IsOnnxPath(std::string_view path) {
    constexpr std::string_view kSuffix = ".onnx";
    if (path.size() < kSuffix.size()) return false;
    const size_t start = path.size() - kSuffix.size();
    for (size_t i = 0; i < kSuffix.size(); ++i) {
        const unsigned char c = static_cast<unsigned char>(path[start + i]);
        if (std::tolower(c) != static_cast<unsigned char>(kSuffix[i])) return false;
    }
    return true;
}

void AttachOnnxDiag(VirtualFd &st, std::string_view vpath, bool via_fopen,
                    const maavfs::OverlayFileResult *pack) {
    if (!IsOnnxPath(vpath)) return;
    auto d = std::make_unique<OnnxDiag>();
    const size_t slash = vpath.rfind('/');
    d->name = std::string(slash == std::string_view::npos ? vpath : vpath.substr(slash + 1));
    d->via_fopen = via_fopen;
    if (pack) {
        d->source = PackSource(*pack);
        d->codec = pack->entry.codec;
        d->entry_flags = pack->entry.flags;
        d->has_expected_crc = true;
        d->expected_crc = pack->entry.crc32;
        d->pack_base_offset = pack->archive->BaseOffset();
        d->entry_offset = pack->entry.data_offset;
    } else {
        d->source = "file";
    }
    st.onnx_diag = std::move(d);
}

void LogOnnxOpenFailed(std::string_view vpath, bool via_fopen, const maavfs::OverlayFileResult &pack) {
    if (!IsOnnxPath(vpath)) return;
    const int saved_errno = errno;
    __android_log_print(
        ANDROID_LOG_WARN, kVfsLogTag,
        "onnx open failed: rel=%.*s src=%s via=%s codec=%u size=%" PRIu64 " comp=%u exp_crc=0x%08x errno=%d",
        static_cast<int>(vpath.size()), vpath.data(), PackSource(pack), via_fopen ? "fopen" : "open",
        pack.entry.codec, pack.entry.raw_size, pack.entry.comp_size, pack.entry.crc32, saved_errno);
    errno = saved_errno;
}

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

// 旧条目在锁外析构：~VirtualFd 会读文件、写日志
void RegisterVfd(int fd, std::shared_ptr<VirtualFd> st) {
    std::shared_ptr<VirtualFd> evicted;
    std::lock_guard lock(g_vfd_mu);
    auto [it, inserted] = g_vfds.try_emplace(fd, std::move(st));
    if (inserted) g_vfd_count.fetch_add(1, std::memory_order_release);
    else evicted = std::exchange(it->second, std::move(st));
}

bool UnregisterVfd(int fd) {
    if (fd < 0 || g_vfd_count.load(std::memory_order_acquire) == 0) return false;
    decltype(g_vfds)::node_type removed;
    std::lock_guard lock(g_vfd_mu);
    removed = g_vfds.extract(fd);
    if (removed.empty()) return false;
    g_vfd_count.fetch_sub(1, std::memory_order_release);
    return true;
}

ssize_t VfdRead(VirtualFd &st, void *buf, size_t count) {
    if (st.kind == VfdKind::kDir) {
        errno = EISDIR;
        return -1;
    }
    std::lock_guard lock(st.mu);
    const ssize_t n = ReadAt(st, buf, count, st.pos, false);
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
    return ReadAt(st, buf, count, static_cast<uint64_t>(offset), true);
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
    if (st.onnx_diag) {
        std::lock_guard dlock(st.onnx_diag->mu);
        st.onnx_diag->seek_calls++;
    }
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
    const uint64_t page = PageSize();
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
    auto copy_map = [&](const char *mode, const char *fail_mode) {
        void *p = CopyMap(st, addr, length, prot, flags, off);
        if (st.onnx_diag) RecordOnnxMmap(st, p == MAP_FAILED ? fail_mode : mode, off, length, prot, p, errno);
        return p;
    };
    if (st.kind == VfdKind::kMem) return copy_map("copymap_mem", "failed_mem");

    const uint64_t abs = st.abs_offset + off;
    if ((abs & (page - 1)) == 0) {
        // 页对齐：直接映射底层文件，零拷贝
        void *p = mmap64(addr, length, prot, flags, st.src_fd, static_cast<off64_t>(abs));
        if (p == MAP_FAILED) {
            const int e = errno;
            if (e == EACCES) return copy_map("copymap_eacces", "failed_eacces");
            if (st.onnx_diag) RecordOnnxMmap(st, "failed_direct", off, length, prot, MAP_FAILED, e);
            if (st.onnx_diag || ShouldLogIoWarn()) {
                __android_log_print(
                    ANDROID_LOG_WARN, kVfsLogTag,
                    "mmap aligned failed src_fd=%d abs=%" PRIu64 " page=%" PRIu64 " len=%zu flags=0x%x errno=%d",
                    st.src_fd, abs, page, length, flags, e);
            }
            errno = e;
            return MAP_FAILED;
        }
        if (st.onnx_diag) RecordOnnxMmap(st, "direct", off, length, prot, p, 0);
        return p;
    }
    int fixed_mask = MAP_FIXED;
#ifdef MAP_FIXED_NOREPLACE
    fixed_mask |= MAP_FIXED_NOREPLACE;
#endif
    if (flags & fixed_mask) return copy_map("copymap_fixed", "failed_fixed");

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
        const int e = errno;
        if (e == EACCES) return copy_map("copymap_eacces", "failed_eacces");
        if (st.onnx_diag) RecordOnnxMmap(st, "failed_unaligned", off, length, prot, MAP_FAILED, e);
        if (st.onnx_diag || ShouldLogIoWarn()) {
            __android_log_print(
                ANDROID_LOG_WARN, kVfsLogTag,
                "mmap unaligned failed src_fd=%d abs=%" PRIu64 " aligned=%" PRIu64 " delta=%zu page=%" PRIu64 " len=%zu flags=0x%x errno=%d",
                st.src_fd, abs, aligned, delta, page, length, flags, e);
        }
        errno = e;
        return MAP_FAILED;
    }
    void *user = static_cast<uint8_t *>(base) + delta;
    {
        std::lock_guard lock(g_mmap_mu);
        if (g_fixups.insert_or_assign(user, MmapFixup{base, mapped_len}).second) {
            g_fixup_count.fetch_add(1, std::memory_order_release);
        }
    }
    if (st.onnx_diag) RecordOnnxMmap(st, "unaligned", off, length, prot, user, 0);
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
