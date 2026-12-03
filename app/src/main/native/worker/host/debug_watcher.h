#ifndef MAAMEOW_DEBUG_WATCHER_H
#define MAAMEOW_DEBUG_WATCHER_H

#include <functional>
#include <string>

// 递归监听 worker 本地 debug 目录，0.5 秒内的变化合并成一次提示
// 只用来触发 App 对账，漏事件（队列溢出、新目录竞态）不影响正确性
namespace maameow::whost {

bool StartDebugWatcher(const std::string &root, std::function<void()> on_change);

} // namespace maameow::whost

#endif // MAAMEOW_DEBUG_WATCHER_H
