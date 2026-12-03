#ifndef MAAMEOW_WORKER_CRASH_GUARD_H
#define MAAMEOW_WORKER_CRASH_GUARD_H

#include <csignal>

// 接管 MaaCore 的崩溃处理：MaaCore 用 std::signal 注册处理函数，处理完调 _Exit(1) 不重抛
// 包装后先置位状态页、调 MaaCore 的处理函数，再在 _Exit 里恢复系统处理并重抛，拿 tombstone 与 WTERMSIG
namespace maameow::crash {

void Init(); // hook 库装好之后调用，记下它们的代码段
void AttachStatusPage(void *page);

// signal() 的 hook：接管时返回 true 并写 *prev
bool OnSignal(int sig, sighandler_t handler, sighandler_t *prev);
// _Exit() 的 hook：已进入崩溃处理时不返回
void OnExit();

} // namespace maameow::crash

#endif // MAAMEOW_WORKER_CRASH_GUARD_H
