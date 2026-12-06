#ifndef MAAMEOW_WORKER_CORE_API_H
#define MAAMEOW_WORKER_CORE_API_H

#include <cstdint>
#include <string>
#include <vector>

// libMaaCore 的 C API；按绝对路径 dlopen(RTLD_LOCAL)，依赖由 linker 经 LD_LIBRARY_PATH 展开
namespace maameow::core {

bool Load(const std::string &path, std::string *err);

const char *Version();

// AsstSetUserDir 必须是第一个 Asst 调用（AsstGetVersion 除外）：Logger 首次使用时就固定了 UserDir
bool SetUserDir(const std::string &path);
bool UserDirSet();

bool LoadResource(const std::string &path);
void SetConnectionExtras(const std::string &name, const std::string &extras);

// 实例：调用期间持有租约，Destroy 先阻断新调用、在锁外 Stop、等在途调用排空后再 AsstDestroy
bool Create();
void Destroy();
bool HasInstance();

bool SetInstanceOption(int32_t key, const std::string &value, bool *ok);
bool AsyncConnect(const std::string &adb, const std::string &address, const std::string &config,
                  bool block, int32_t *call_id);
bool Connected(bool *ok);
bool AppendTask(const std::string &type, const std::string &params, int32_t *task_id);
bool SetTaskParams(int32_t id, const std::string &params, bool *ok);
bool GetTasksList(std::vector<int32_t> *ids);
bool Start(bool *ok);
bool Stop(bool *ok);
bool Running(bool *ok);
// 以上返回 false 表示没有可用实例

} // namespace maameow::core

#endif // MAAMEOW_WORKER_CORE_API_H
