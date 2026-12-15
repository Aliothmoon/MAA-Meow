#ifndef MAAMEOW_WORKER_VFS_FD_H
#define MAAMEOW_WORKER_VFS_FD_H

#include "pack_reader.h"

#include <cstdint>
#include <cstdio>
#include <dirent.h>
#include <memory>
#include <mutex>
#include <string_view>
#include <sys/stat.h>
#include <vector>

// 只读虚拟文件：返回给 MaaCore 的是占位 /dev/null fd，接 fd 的调用按表模拟
namespace maameow::vfs {

enum class VfdKind {
    kStored, // 底层 fd 的一段区间（pak stored 条目、FILE 节点），可零拷贝 mmap
    kMem,    // 解压到内存的 deflate 条目
    kDir,
};

struct OnnxDiag;

struct VirtualFd {
    VfdKind kind = VfdKind::kStored;
    std::shared_ptr<const void> keep; // 保活底层 fd 的持有者
    int src_fd = -1;
    uint64_t abs_offset = 0;
    uint64_t size = 0;
    std::shared_ptr<const std::vector<uint8_t>> mem;
    std::vector<maavfs::DirListItem> dir_items;
    std::unique_ptr<OnnxDiag> onnx_diag;

    std::mutex mu;
    uint64_t pos = 0;

    VirtualFd();
    ~VirtualFd();
};

std::shared_ptr<VirtualFd> MakeStored(std::shared_ptr<const void> keep, int src_fd,
                                      uint64_t abs_offset, uint64_t size);
std::shared_ptr<VirtualFd> MakeFromPack(const maavfs::OverlayFileResult &res); // 失败置 errno 返回空
std::shared_ptr<VirtualFd> MakeDir(std::vector<maavfs::DirListItem> items);

bool IsOnnxPath(std::string_view path);
// 仅 .onnx 生效；pack 为空表示 FILE 挂载
void AttachOnnxDiag(VirtualFd &st, std::string_view vpath, bool via_fopen,
                    const maavfs::OverlayFileResult *pack);
void LogOnnxOpenFailed(std::string_view vpath, bool via_fopen, const maavfs::OverlayFileResult &pack);

int OpenVfd(std::shared_ptr<VirtualFd> st, int flags);
FILE *OpenVfdStream(std::shared_ptr<VirtualFd> st);
// fdopen 接管 fd：流关闭时解绑并关闭占位 fd
FILE *FdopenVfd(int fd, std::shared_ptr<VirtualFd> st);

std::shared_ptr<VirtualFd> LookupVfd(int fd);
void RegisterVfd(int fd, std::shared_ptr<VirtualFd> st);
bool UnregisterVfd(int fd);

ssize_t VfdRead(VirtualFd &st, void *buf, size_t count);
ssize_t VfdPread(VirtualFd &st, void *buf, size_t count, off64_t offset);
off64_t VfdLseek(VirtualFd &st, off64_t offset, int whence);
void VfdFstat(const VirtualFd &st, struct stat *out);
void *VfdMmap(VirtualFd &st, void *addr, size_t length, int prot, int flags, off64_t offset);
// munmap 命中非页对齐映射的修正记录时还原真实区间并返回 true
bool UnmapFixup(void *addr, int *rc);

// owned_fd：fdopendir 接管的占位 fd，closedir 时才解绑关闭，之前号码不能被复用
DIR *OpenVirtualDir(std::vector<maavfs::DirListItem> items, int owned_fd = -1);
bool IsVirtualDir(DIR *dir);
struct dirent *ReadVirtualDir(DIR *dir);
bool CloseVirtualDir(DIR *dir);

void FillStatDir(struct stat *st);
void FillStatFile(struct stat *st, uint64_t size);

} // namespace maameow::vfs

#endif // MAAMEOW_WORKER_VFS_FD_H
