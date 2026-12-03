#ifndef MAAMEOW_PACK_FORMAT_H
#define MAAMEOW_PACK_FORMAT_H

#include <cstddef>
#include <cstdint>

namespace maavfs {

inline constexpr uint8_t kPackMagic[8] = {'M', 'A', 'A', 'P', 'A', 'K', 1, 0};

inline constexpr uint32_t kPackFlagDelta = 1u << 0;
inline constexpr uint32_t kPackFlagHasWhiteouts = 1u << 1;

inline constexpr uint32_t kPackCodecStored = 0;
inline constexpr uint32_t kPackCodecDeflate = 2;

inline constexpr uint32_t kPackEntryFlagPageAligned = 1u << 0;
inline constexpr uint32_t kPackChildDirBit = 1u << 31;
inline constexpr uint32_t kPackChildIdxMask = 0x7FFFFFFFu;

#pragma pack(push, 1)

struct PackHeader {
    uint8_t magic[8];
    uint32_t flags;
    uint32_t entry_count;
    uint32_t dir_count;
    uint32_t child_count;
    uint32_t whiteout_count;
    uint32_t string_pool_size;
    uint64_t index_offset;
    uint64_t index_size;
    char version[32];
    uint8_t reserved[16];
};

struct PackFileEntry {
    uint32_t path_off;
    uint32_t path_len;
    uint32_t name_off;
    uint32_t name_len;
    uint64_t data_offset;
    uint64_t raw_size;
    uint32_t comp_size;
    uint32_t crc32;
    uint32_t codec;
    uint32_t flags;
};

struct PackDirEntry {
    uint32_t path_off;
    uint32_t path_len;
    uint32_t name_off;
    uint32_t name_len;
    uint32_t first_child;
    uint32_t child_count;
};

struct PackChildEntry {
    uint32_t name_off;
    uint32_t name_len;
    uint32_t packed_ref;
};

struct PackWhiteoutEntry {
    uint32_t path_off;
    uint32_t path_len;
};

#pragma pack(pop)

static_assert(sizeof(PackHeader) == 96, "PackHeader must be 96 bytes");
static_assert(sizeof(PackFileEntry) == 48, "PackFileEntry must be 48 bytes");
static_assert(sizeof(PackDirEntry) == 24, "PackDirEntry must be 24 bytes");
static_assert(sizeof(PackChildEntry) == 12, "PackChildEntry must be 12 bytes");
static_assert(sizeof(PackWhiteoutEntry) == 8, "PackWhiteoutEntry must be 8 bytes");

inline constexpr size_t AlignUp8(size_t v) {
    return (v + 7u) & ~size_t(7u);
}

} // namespace maavfs

#endif // MAAMEOW_PACK_FORMAT_H
