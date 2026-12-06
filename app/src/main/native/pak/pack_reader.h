#ifndef MAAMEOW_PACK_READER_H
#define MAAMEOW_PACK_READER_H

#include "pack_format.h"

#include <cstdint>
#include <memory>
#include <string>
#include <string_view>
#include <sys/types.h>
#include <vector>

namespace maavfs {

struct DirListItem {
    std::string name;
    bool is_dir = false;
};

// 单份 .pak 只读视图（仅 mmap 索引区，零堆解析）
class PackArchive {
public:
    ~PackArchive();

    PackArchive(const PackArchive &) = delete;
    PackArchive &operator=(const PackArchive &) = delete;

    static std::shared_ptr<PackArchive> OpenFile(const std::string &pack_path);
    static std::shared_ptr<PackArchive> OpenFromFd(int borrowed_fd,
                                                  uint64_t base_offset,
                                                  uint64_t pack_size);

    int Fd() const { return fd_; }
    uint64_t BaseOffset() const { return base_offset_; }
    uint64_t PackSize() const { return pack_size_; }
    std::string_view Version() const { return version_; }

    const PackFileEntry *FindFile(std::string_view rel_path) const;
    const PackDirEntry *FindDir(std::string_view rel_dir) const;
    bool IsWhiteout(std::string_view rel_path) const;

    uint64_t AbsoluteDataOffset(const PackFileEntry &entry) const {
        return base_offset_ + entry.data_offset;
    }

    uint32_t EntryCount() const { return entry_count_; }
    const PackFileEntry &FileEntryAt(uint32_t idx) const { return file_table_[idx]; }
    uint32_t WhiteoutCount() const { return whiteout_count_; }

    std::string_view WhiteoutAt(uint32_t idx) const {
        const PackWhiteoutEntry &w = whiteout_table_[idx];
        return std::string_view(string_pool_ + w.path_off, w.path_len);
    }

    std::string_view GetString(uint32_t off, uint32_t len) const {
        return std::string_view(string_pool_ + off, len);
    }

    const PackChildEntry *ChildAt(uint32_t idx) const {
        return &child_table_[idx];
    }

    bool ReadFileData(const PackFileEntry &entry, uint8_t *dst, size_t dst_size) const;
    bool ReadFileAlloc(const PackFileEntry &entry, std::vector<uint8_t> &out) const;

private:
    PackArchive() = default;
    bool InitMapped(int fd, uint64_t base_offset, uint64_t pack_size);
    bool ValidateIndexTables() const;

    int fd_ = -1;
    uint64_t base_offset_ = 0;
    uint64_t pack_size_ = 0;
    std::string version_;

    void *index_map_base_ = nullptr;
    size_t index_map_len_ = 0;

    const char *string_pool_ = nullptr;
    uint32_t string_pool_size_ = 0;
    const PackFileEntry *file_table_ = nullptr;
    uint32_t entry_count_ = 0;
    const PackDirEntry *dir_table_ = nullptr;
    uint32_t dir_count_ = 0;
    const PackChildEntry *child_table_ = nullptr;
    uint32_t child_count_ = 0;
    const PackWhiteoutEntry *whiteout_table_ = nullptr;
    uint32_t whiteout_count_ = 0;
};

struct OverlayFileResult {
    std::shared_ptr<PackArchive> archive;
    PackFileEntry entry{};
    bool found = false;
};

// 双层只读 Overlay（InitVfs 初始化后只读不可变，零锁并发查询）
class PackOverlay {
public:
    void SetArchives(std::shared_ptr<PackArchive> base, std::shared_ptr<PackArchive> upper);

    OverlayFileResult LookupFile(std::string_view rel_path) const;
    bool ExistsDir(std::string_view rel_dir) const;
    bool ListDir(std::string_view rel_dir, std::vector<DirListItem> &out) const;

private:
    std::shared_ptr<PackArchive> base_;
    std::shared_ptr<PackArchive> upper_;
};

} // namespace maavfs

#endif // MAAMEOW_PACK_READER_H
