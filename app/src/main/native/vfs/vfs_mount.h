#ifndef MAAMEOW_VFS_MOUNT_H
#define MAAMEOW_VFS_MOUNT_H

#include <string>
#include <string_view>
#include <vector>

namespace maavfs {

class PackOverlay;

inline constexpr std::string_view kVfsRoot = "/maa_vfs";
inline constexpr std::string_view kVfsPrefix = "/maa_vfs/";

enum class RouteKind {
    PASSTHROUGH = 0, // 非 /maa_vfs 路径，直通原生 libc
    VIRTUAL_DIR,     // 合成目录节点（/maa_vfs, /maa_vfs/base, /maa_vfs/work 等）
    PACK_OVERLAY,     // 只读 .pak Overlay（base 与 global/<c> 子树投影）
    BIND_RW,         // 可写路径前缀替换（work/debug 与 work/cache）
    NOT_FOUND,       // /maa_vfs 下未挂载的无效路径
};

struct VfsRoute {
    RouteKind kind = RouteKind::PASSTHROUGH;
    std::string norm_vfs_path; // 规整后的 /maa_vfs/... 路径
    std::string rel_path;      // 相对挂载点的路径（"" 表示挂载点根目录本身）
    std::string real_path;     // BIND_RW 改写后的真实物理路径
    std::vector<std::string> virtual_children;
};

// InitVfs 初始化后只读不可变，Resolve 全路径零锁
class VfsMountTable {
public:
    void Configure(std::string debug_dir, std::string cache_dir,
                   const PackOverlay *overlay = nullptr);

    static bool IsVfsPath(const char *path);
    static bool NormalizeVfsPath(std::string_view raw, std::string &out);

    VfsRoute Resolve(const char *path) const;

private:
    std::string debug_dir_; // 外置 Maa/debug
    std::string cache_dir_; // 内部 ext4 files/maa/cache
    const PackOverlay *overlay_ = nullptr;
};

} // namespace maavfs

#endif // MAAMEOW_VFS_MOUNT_H
