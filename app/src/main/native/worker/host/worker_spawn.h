#ifndef MAAMEOW_WORKER_SPAWN_H
#define MAAMEOW_WORKER_SPAWN_H

#include <string>
#include <sys/types.h>

namespace maameow::whost {

struct SpawnedWorker {
    pid_t pid = -1;
    int ctrl = -1;
    int bridge = -1;
    int event = -1;
    int lifeline = -1; // 写端，关闭即通知 worker 退出
};

// 拉起 <lib_dir>/libmaacore_worker.so；子进程 fd 3..6 = ctrl/bridge/event/lifeline 读端
// stderr_fd < 0 时子进程 stderr 指向 /dev/null，否则 dup 进去（调用方的 fd 不动）；返回的 fd 都带 CLOEXEC
bool SpawnWorker(const std::string &lib_dir, int stderr_fd, SpawnedWorker *out, std::string *err, int status_fd = -1);

void CloseWorkerFds(SpawnedWorker *w);

} // namespace maameow::whost

#endif // MAAMEOW_WORKER_SPAWN_H
