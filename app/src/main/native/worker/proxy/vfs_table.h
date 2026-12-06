#ifndef MAAMEOW_WORKER_VFS_TABLE_H
#define MAAMEOW_WORKER_VFS_TABLE_H

#include "pack_reader.h"
#include "vfs_fixed.h"
#include "worker_wire.h"

#include <map>
#include <memory>
#include <string>
#include <string_view>
#include <vector>

// 挂载表：MaaCore 只看得到 /maa_vfs，按 App 下发的表解析
namespace maameow::vfs {

inline constexpr std::string_view kRoot = "/maa_vfs";

// 节点被替换后，仍打开着的句柄靠引用计数保活底层 fd
struct OwnedFd {
    int fd;

    explicit OwnedFd(int f) : fd(f) {}
    ~OwnedFd();
    OwnedFd(const OwnedFd &) = delete;
    OwnedFd &operator=(const OwnedFd &) = delete;
};

struct FileNode {
    std::shared_ptr<OwnedFd> src;
    uint64_t size = 0;
};

struct PackMount {
    std::string vpath;
    maavfs::PackOverlay overlay;
    std::shared_ptr<maavfs::PackArchive> layers[2];
};

struct LocalMount {
    std::string vpath;
    std::string real;      // 换算目标
    std::string canonical; // real 的 realpath，用于反向换算
};

// 不可变快照；写侧拷贝后整体替换
struct Table {
    std::vector<PackMount> packs;
    std::map<std::string, FileNode, std::less<>> files;
    std::vector<LocalMount> locals;
    // 合成目录 → {子项名 → 是否目录}；由上面三类挂载点的祖先路径推出
    std::map<std::string, std::map<std::string, bool>, std::less<>> dirs;

    void RebuildDirs();
};

enum class RouteKind {
    kPassthrough, // 不是 /maa_vfs 路径
    kNotFound,
    kDir,         // 合成目录
    kPack,
    kFile,
    kLocal,
    kFixed,
};

struct Route {
    RouteKind kind = RouteKind::kPassthrough;
    std::string norm;
    std::string rel; // kPack：pak 内相对路径；kLocal：真实路径
    std::shared_ptr<const Table> table;
    const PackMount *pack = nullptr;
    const LocalMount *local = nullptr;
    const std::map<std::string, bool> *children = nullptr; // kDir
    FileNode file;
    fixed::Target fixed = fixed::kNone;
};

bool IsVfsPath(const char *path);
bool Normalize(std::string_view raw, std::string &out);

std::shared_ptr<const Table> CurrentTable();
Route Resolve(const char *path);

// 执行 kMountLayers / kAppendTask 附带的挂载：先删 clear 前缀下的节点再加 entries，fd 从 msg 取走
bool ApplyMounts(const std::vector<std::string> &clear,
                 const std::vector<wproto::MountEntry> &entries,
                 wproto::Message &msg,
                 std::string *err);

} // namespace maameow::vfs

#endif // MAAMEOW_WORKER_VFS_TABLE_H
