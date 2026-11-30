#ifndef MAAMEOW_VFS_HOOKS_H
#define MAAMEOW_VFS_HOOKS_H

#include <cstdint>
#include <string>

namespace maavfs {

bool InitVfs(int base_apk_fd,
             uint64_t base_pack_offset,
             uint64_t base_pack_size,
             const std::string &overlay_pack_path,
             const std::string &debug_dir,
             const std::string &cache_dir);

} // namespace maavfs

#endif // MAAMEOW_VFS_HOOKS_H
