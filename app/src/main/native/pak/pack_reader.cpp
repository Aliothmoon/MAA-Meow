#include "pack_reader.h"

#include <android/log.h>
#include <climits>
#include <cstring>
#include <fcntl.h>
#include <sys/mman.h>
#include <sys/stat.h>
#include <unistd.h>
#include <zlib.h>

#define VFS_LOG_TAG "MaaVfsPack"
#define VFS_LOGI(...) __android_log_print(ANDROID_LOG_INFO, VFS_LOG_TAG, __VA_ARGS__)
#define VFS_LOGW(...) __android_log_print(ANDROID_LOG_WARN, VFS_LOG_TAG, __VA_ARGS__)
#define VFS_LOGE(...) __android_log_print(ANDROID_LOG_ERROR, VFS_LOG_TAG, __VA_ARGS__)

namespace maavfs {

namespace {

// deflate 理论压缩比上限约 1032:1
constexpr uint64_t kMaxDeflateRatio = 1032;
// 单个解压条目上限，资源里最大的 JSON 远小于此
constexpr uint64_t kMaxInflatedSize = 256ull << 20;

inline bool RangeWithin(uint64_t off, uint64_t len, uint64_t total) {
    return off <= total && len <= total - off;
}

int CompareUnsigned(std::string_view a, std::string_view b) {
    const size_t n = a.size() < b.size() ? a.size() : b.size();
    if (n > 0) {
        int c = std::memcmp(a.data(), b.data(), n);
        if (c != 0) return c;
    }
    if (a.size() < b.size()) return -1;
    if (a.size() > b.size()) return 1;
    return 0;
}

template <typename Entry>
const Entry *BinarySearchByPath(const Entry *table,
                                uint32_t count,
                                const char *string_pool,
                                std::string_view key) {
    uint32_t lo = 0, hi = count;
    while (lo < hi) {
        uint32_t mid = lo + ((hi - lo) >> 1);
        const Entry &e = table[mid];
        const std::string_view cur(string_pool + e.path_off, e.path_len);
        const int cmp = CompareUnsigned(cur, key);
        if (cmp == 0) return &e;
        if (cmp < 0) lo = mid + 1;
        else hi = mid;
    }
    return nullptr;
}

bool PreadExact(int fd, void *buf, size_t len, uint64_t offset) {
    auto *dst = static_cast<uint8_t *>(buf);
    size_t done = 0;
    while (done < len) {
        ssize_t n = pread64(fd, dst + done, len - done, static_cast<off64_t>(offset + done));
        if (n <= 0) {
            if (n < 0 && errno == EINTR) continue;
            return false;
        }
        done += static_cast<size_t>(n);
    }
    return true;
}

bool InflateRaw(const uint8_t *src, size_t src_len, uint8_t *dst, size_t dst_len) {
    if (dst_len == 0) return true;
    if (!src || !dst || src_len > UINT_MAX || dst_len > UINT_MAX) return false;
    z_stream zs{};
    if (inflateInit2(&zs, -MAX_WBITS) != Z_OK) return false;
    zs.next_in = const_cast<Bytef *>(src);
    zs.avail_in = static_cast<uInt>(src_len);
    zs.next_out = dst;
    zs.avail_out = static_cast<uInt>(dst_len);
    const int rc = inflate(&zs, Z_FINISH);
    const bool ok = rc == Z_STREAM_END && zs.total_out == dst_len;
    if (!ok) {
        VFS_LOGE("inflate failed: rc=%d expected=%zu got=%lu", rc, dst_len, zs.total_out);
    }
    inflateEnd(&zs);
    return ok;
}

} // namespace

PackArchive::~PackArchive() {
    if (index_map_base_ && index_map_base_ != MAP_FAILED) {
        munmap(index_map_base_, index_map_len_);
    }
    if (fd_ >= 0) {
        close(fd_);
    }
}

std::shared_ptr<PackArchive> PackArchive::OpenFile(const std::string &pack_path) {
    int fd = open(pack_path.c_str(), O_RDONLY | O_CLOEXEC);
    if (fd < 0) {
        VFS_LOGW("OpenFile(%s) failed errno=%d", pack_path.c_str(), errno);
        return nullptr;
    }
    struct stat st{};
    if (fstat(fd, &st) != 0 || st.st_size < static_cast<off_t>(sizeof(PackHeader))) {
        close(fd);
        return nullptr;
    }
    auto archive = std::shared_ptr<PackArchive>(new PackArchive());
    if (!archive->InitMapped(fd, 0, static_cast<uint64_t>(st.st_size))) {
        return nullptr;
    }
    VFS_LOGI("Opened pack %s: entries=%u dirs=%u whiteouts=%u ver=%s",
             pack_path.c_str(), archive->entry_count_, archive->dir_count_,
             archive->whiteout_count_, archive->version_.c_str());
    return archive;
}

std::shared_ptr<PackArchive> PackArchive::OpenFromFd(int borrowed_fd,
                                                   uint64_t base_offset,
                                                   uint64_t pack_size) {
    if (borrowed_fd < 0) return nullptr;
    int fd = fcntl(borrowed_fd, F_DUPFD_CLOEXEC, 0);
    if (fd < 0) {
        VFS_LOGE("OpenFromFd: F_DUPFD_CLOEXEC(%d) failed errno=%d", borrowed_fd, errno);
        return nullptr;
    }
    auto archive = std::shared_ptr<PackArchive>(new PackArchive());
    if (!archive->InitMapped(fd, base_offset, pack_size)) {
        return nullptr;
    }
    VFS_LOGI("Opened APK pack fd=%d @off=%llu (mod16k=%llu): entries=%u dirs=%u ver=%s",
             fd,
             static_cast<unsigned long long>(base_offset),
             static_cast<unsigned long long>(base_offset % 16384),
             archive->entry_count_, archive->dir_count_, archive->version_.c_str());
    return archive;
}

bool PackArchive::InitMapped(int fd, uint64_t base_offset, uint64_t pack_size) {
    fd_ = fd;
    base_offset_ = base_offset;
    pack_size_ = pack_size;

    if (pack_size > UINT64_MAX - base_offset) {
        VFS_LOGE("PackArchive: base_offset + pack_size overflow");
        return false;
    }
    struct stat st{};
    if (fstat(fd_, &st) != 0 || !S_ISREG(st.st_mode) ||
        base_offset + pack_size > static_cast<uint64_t>(st.st_size)) {
        VFS_LOGE("PackArchive: pack range %llu+%llu exceeds file size %lld",
                 static_cast<unsigned long long>(base_offset), static_cast<unsigned long long>(pack_size),
                 static_cast<long long>(st.st_size));
        return false;
    }

    PackHeader hdr{};
    if (pack_size < sizeof(PackHeader) || !PreadExact(fd_, &hdr, sizeof(hdr), base_offset_)) {
        VFS_LOGE("PackArchive: failed to read header");
        return false;
    }
    if (std::memcmp(hdr.magic, kPackMagic, sizeof(kPackMagic)) != 0) {
        VFS_LOGE("PackArchive: invalid magic");
        return false;
    }
    if (hdr.index_size == 0 || !RangeWithin(hdr.index_offset, hdr.index_size, pack_size)) {
        VFS_LOGE("PackArchive: invalid index bounds off=%llu sz=%llu pack=%llu",
                 static_cast<unsigned long long>(hdr.index_offset),
                 static_cast<unsigned long long>(hdr.index_size),
                 static_cast<unsigned long long>(pack_size));
        return false;
    }

    const uint64_t pool_padded = (static_cast<uint64_t>(hdr.string_pool_size) + 7u) & ~uint64_t(7u);
    const uint64_t file_bytes = static_cast<uint64_t>(hdr.entry_count) * sizeof(PackFileEntry);
    const uint64_t dir_bytes = static_cast<uint64_t>(hdr.dir_count) * sizeof(PackDirEntry);
    const uint64_t raw_child_bytes = static_cast<uint64_t>(hdr.child_count) * sizeof(PackChildEntry);
    const uint64_t child_bytes = (raw_child_bytes + 7u) & ~uint64_t(7u);
    const uint64_t whiteout_bytes = static_cast<uint64_t>(hdr.whiteout_count) * sizeof(PackWhiteoutEntry);
    const uint64_t expected_idx = pool_padded + file_bytes + dir_bytes + child_bytes + whiteout_bytes;
    if (expected_idx > hdr.index_size || hdr.index_size > static_cast<uint64_t>(SIZE_MAX)) {
        VFS_LOGE("PackArchive: index size mismatch expected=%llu actual=%llu",
                 static_cast<unsigned long long>(expected_idx),
                 static_cast<unsigned long long>(hdr.index_size));
        return false;
    }

    const long page_sz_raw = sysconf(_SC_PAGESIZE);
    const uint64_t page_sz = page_sz_raw > 0 ? static_cast<uint64_t>(page_sz_raw) : 4096u;
    const uint64_t abs_idx_off = base_offset_ + hdr.index_offset;
    const uint64_t aligned_off = abs_idx_off & ~(page_sz - 1u);
    const uint64_t delta = abs_idx_off - aligned_off;
    if (hdr.index_size > static_cast<uint64_t>(SIZE_MAX) - delta) {
        VFS_LOGE("PackArchive: index map length overflow");
        return false;
    }
    const size_t map_len = static_cast<size_t>(hdr.index_size + delta);

    void *mapped = mmap64(nullptr, map_len, PROT_READ, MAP_PRIVATE, fd_,
                          static_cast<off64_t>(aligned_off));
    if (mapped == MAP_FAILED) {
        VFS_LOGE("PackArchive: mmap index failed errno=%d", errno);
        return false;
    }

    index_map_base_ = mapped;
    index_map_len_ = map_len;

    const auto *idx_ptr = static_cast<const uint8_t *>(mapped) + static_cast<size_t>(delta);
    string_pool_ = reinterpret_cast<const char *>(idx_ptr);
    string_pool_size_ = hdr.string_pool_size;
    file_table_ = reinterpret_cast<const PackFileEntry *>(idx_ptr + pool_padded);
    entry_count_ = hdr.entry_count;
    dir_table_ = reinterpret_cast<const PackDirEntry *>(idx_ptr + pool_padded + file_bytes);
    dir_count_ = hdr.dir_count;
    child_table_ = reinterpret_cast<const PackChildEntry *>(
            idx_ptr + pool_padded + file_bytes + dir_bytes);
    child_count_ = hdr.child_count;
    whiteout_table_ = reinterpret_cast<const PackWhiteoutEntry *>(
            idx_ptr + pool_padded + file_bytes + dir_bytes + child_bytes);
    whiteout_count_ = hdr.whiteout_count;

    if (!ValidateIndexTables()) {
        VFS_LOGE("PackArchive: index table validation failed");
        return false;
    }

    size_t ver_len = strnlen(hdr.version, sizeof(hdr.version));
    version_.assign(hdr.version, ver_len);
    return true;
}

bool PackArchive::ValidateIndexTables() const {
    for (uint32_t i = 0; i < entry_count_; ++i) {
        const PackFileEntry &e = file_table_[i];
        if (!RangeWithin(e.path_off, e.path_len, string_pool_size_) ||
            !RangeWithin(e.name_off, e.name_len, string_pool_size_)) {
            return false;
        }
        if (e.codec != kPackCodecStored && e.codec != kPackCodecDeflate) {
            return false;
        }
        if (e.raw_size > 0) {
            // 损坏的 raw_size 会在解压前按它分配内存，得先卡住，否则 bad_alloc 直接 abort
            if (e.codec == kPackCodecDeflate &&
                (e.comp_size == 0 || e.raw_size > kMaxInflatedSize ||
                 e.raw_size > static_cast<uint64_t>(e.comp_size) * kMaxDeflateRatio)) {
                return false;
            }
            const uint64_t payload_size = (e.codec == kPackCodecStored)
                                          ? e.raw_size
                                          : static_cast<uint64_t>(e.comp_size);
            if (!RangeWithin(e.data_offset, payload_size, pack_size_)) {
                return false;
            }
        }
    }
    for (uint32_t i = 0; i < dir_count_; ++i) {
        const PackDirEntry &d = dir_table_[i];
        if (!RangeWithin(d.path_off, d.path_len, string_pool_size_) ||
            !RangeWithin(d.name_off, d.name_len, string_pool_size_) ||
            !RangeWithin(d.first_child, d.child_count, child_count_)) {
            return false;
        }
    }
    for (uint32_t i = 0; i < child_count_; ++i) {
        const PackChildEntry &c = child_table_[i];
        if (!RangeWithin(c.name_off, c.name_len, string_pool_size_)) {
            return false;
        }
        const uint32_t target = c.packed_ref & kPackChildIdxMask;
        const bool is_dir = (c.packed_ref & kPackChildDirBit) != 0;
        if (is_dir ? (target >= dir_count_) : (target >= entry_count_)) {
            return false;
        }
    }
    for (uint32_t i = 0; i < whiteout_count_; ++i) {
        const PackWhiteoutEntry &w = whiteout_table_[i];
        if (!RangeWithin(w.path_off, w.path_len, string_pool_size_)) {
            return false;
        }
    }
    return true;
}

const PackFileEntry *PackArchive::FindFile(std::string_view rel_path) const {
    return BinarySearchByPath(file_table_, entry_count_, string_pool_, rel_path);
}

const PackDirEntry *PackArchive::FindDir(std::string_view rel_dir) const {
    return BinarySearchByPath(dir_table_, dir_count_, string_pool_, rel_dir);
}

bool PackArchive::IsWhiteout(std::string_view rel_path) const {
    return BinarySearchByPath(whiteout_table_, whiteout_count_, string_pool_, rel_path) != nullptr;
}

bool PackArchive::ReadFileData(const PackFileEntry &entry, uint8_t *dst, size_t dst_size) const {
    if (entry.raw_size == 0) return true;
    if (dst_size < entry.raw_size) return false;
    const uint64_t abs_off = AbsoluteDataOffset(entry);
    if (entry.codec == kPackCodecStored) {
        return PreadExact(fd_, dst, static_cast<size_t>(entry.raw_size), abs_off);
    }
    if (entry.codec == kPackCodecDeflate) {
        std::vector<uint8_t> comp(entry.comp_size);
        if (!PreadExact(fd_, comp.data(), comp.size(), abs_off)) return false;
        return InflateRaw(comp.data(), comp.size(), dst,
                          static_cast<size_t>(entry.raw_size));
    }
    return false;
}

bool PackArchive::ReadFileAlloc(const PackFileEntry &entry, std::vector<uint8_t> &out) const {
    out.resize(static_cast<size_t>(entry.raw_size));
    if (entry.raw_size == 0) return true;
    if (!ReadFileData(entry, out.data(), out.size())) {
        out.clear();
        return false;
    }
    return true;
}

void PackOverlay::SetArchives(std::shared_ptr<PackArchive> base, std::shared_ptr<PackArchive> upper) {
    base_ = std::move(base);
    upper_ = std::move(upper);
}

OverlayFileResult PackOverlay::LookupFile(std::string_view rel_path) const {
    if (upper_) {
        if (const PackFileEntry *e = upper_->FindFile(rel_path)) {
            return OverlayFileResult{upper_, *e, true, true};
        }
        if (upper_->IsWhiteout(rel_path)) {
            return OverlayFileResult{};
        }
    }
    if (base_) {
        if (const PackFileEntry *e = base_->FindFile(rel_path)) {
            return OverlayFileResult{base_, *e, true, false};
        }
    }
    return OverlayFileResult{};
}

bool PackOverlay::ExistsDir(std::string_view rel_dir) const {
    if (upper_) {
        if (upper_->FindDir(rel_dir)) return true;
        if (!rel_dir.empty() && upper_->IsWhiteout(rel_dir)) return false;
    }
    if (base_ && base_->FindDir(rel_dir)) {
        return true;
    }
    return false;
}

bool PackOverlay::ListDir(std::string_view rel_dir, std::vector<DirListItem> &out) const {
    out.clear();
    const PackDirEntry *udir = upper_ ? upper_->FindDir(rel_dir) : nullptr;
    const PackDirEntry *bdir = nullptr;
    if (base_ && !(upper_ && !rel_dir.empty() && upper_->IsWhiteout(rel_dir))) {
        bdir = base_->FindDir(rel_dir);
    }
    if (!udir && !bdir) return false;

    auto fullChildPath = [rel_dir](std::string_view name) {
        std::string full;
        if (rel_dir.empty()) {
            full.assign(name);
        } else {
            full.reserve(rel_dir.size() + 1 + name.size());
            full.append(rel_dir);
            full.push_back('/');
            full.append(name);
        }
        return full;
    };

    uint32_t ui = 0, un = udir ? udir->child_count : 0;
    uint32_t bi = 0, bn = bdir ? bdir->child_count : 0;
    out.reserve(un + bn);

    // 双方子节点均按 basename 字典序排列，双指针 O(K) 归并去重并过滤 whiteout
    while (ui < un && bi < bn) {
        const PackChildEntry *uc = upper_->ChildAt(udir->first_child + ui);
        const PackChildEntry *bc = base_->ChildAt(bdir->first_child + bi);
        std::string_view uname = upper_->GetString(uc->name_off, uc->name_len);
        std::string_view bname = base_->GetString(bc->name_off, bc->name_len);
        int cmp = CompareUnsigned(uname, bname);
        if (cmp < 0) {
            out.push_back({std::string(uname), (uc->packed_ref & kPackChildDirBit) != 0});
            ++ui;
        } else if (cmp == 0) {
            out.push_back({std::string(uname), (uc->packed_ref & kPackChildDirBit) != 0});
            ++ui;
            ++bi;
        } else {
            if (!upper_ || !upper_->IsWhiteout(fullChildPath(bname))) {
                out.push_back({std::string(bname), (bc->packed_ref & kPackChildDirBit) != 0});
            }
            ++bi;
        }
    }
    while (ui < un) {
        const PackChildEntry *uc = upper_->ChildAt(udir->first_child + ui);
        std::string_view uname = upper_->GetString(uc->name_off, uc->name_len);
        out.push_back({std::string(uname), (uc->packed_ref & kPackChildDirBit) != 0});
        ++ui;
    }
    while (bi < bn) {
        const PackChildEntry *bc = base_->ChildAt(bdir->first_child + bi);
        std::string_view bname = base_->GetString(bc->name_off, bc->name_len);
        if (!upper_ || !upper_->IsWhiteout(fullChildPath(bname))) {
            out.push_back({std::string(bname), (bc->packed_ref & kPackChildDirBit) != 0});
        }
        ++bi;
    }
    return true;
}

} // namespace maavfs
