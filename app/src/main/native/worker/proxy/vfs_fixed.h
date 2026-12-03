#ifndef MAAMEOW_WORKER_VFS_FIXED_H
#define MAAMEOW_WORKER_VFS_FIXED_H

#include <cstdint>
#include <string_view>

// FIXED 路由：asst.log 两槽与 crash.log 指向 App 预开的 fd
// MaaCore 信号处理里会重开 asst.log、写 crash.log，这里全程只用原子变量，不碰挂载表的锁
namespace maameow::vfs::fixed {

enum Target : int {
    kNone = 0,
    kAsstCurrent, // asst.log
    kAsstBak,     // asst.bak.log
    kCrash,       // crash.log
};

// slot 0 的 vpath 写 asst.log 路径，slot 1 写 asst.bak.log 路径；哪个槽当前由 asst.ctl 决定
// 接管 fd 所有权；vpath 须已规整
void SetAsstSlot(int slot, int fd, std::string_view vpath);
void SetAsstCtl(int fd); // 读出 gen/current，无效时写初始帧
void SetCrash(int fd, std::string_view vpath);

Target Match(std::string_view norm_vpath);
int Fd(Target t); // 未挂载返回 -1

// 模拟 rename(asst.log → asst.bak.log)：当前槽变 bak，另一槽清空后成为当前槽
int RotateAsst();

uint32_t Generation();
int CurrentSlot();

} // namespace maameow::vfs::fixed

#endif // MAAMEOW_WORKER_VFS_FIXED_H
