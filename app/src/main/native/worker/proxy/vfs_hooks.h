#ifndef MAAMEOW_WORKER_VFS_HOOKS_H
#define MAAMEOW_WORKER_VFS_HOOKS_H

#include <cstdint>
#include <string>

namespace maameow::vfs {

// 初始化 shadowhook（arm64）与 bytehook，给 MaaCore 依赖链的 5 个库装文件与崩溃 hook
// 必须在 dlopen libMaaCore 之前调用
bool InstallHooks(std::string *err, void (*on_stage)(int32_t) = nullptr);

} // namespace maameow::vfs

#endif // MAAMEOW_WORKER_VFS_HOOKS_H
