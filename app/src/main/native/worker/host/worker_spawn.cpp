#include "worker_spawn.h"

#include "worker_proto.h"

#include <cerrno>
#include <cstring>
#include <csignal>
#include <fcntl.h>
#include <spawn.h>
#include <sys/socket.h>
#include <unistd.h>
#include <vector>

extern char **environ;

namespace maameow::whost {

namespace {

void CloseIf(int &fd) {
    if (fd >= 0) close(fd);
    fd = -1;
}

// 子进程这端先挪到 ≥10，避免 dup2 到 3..6 时覆盖还没搬的源 fd；同号 dup2 不清 CLOEXEC
int MoveHigh(int fd) {
    const int hi = fcntl(fd, F_DUPFD_CLOEXEC, 10);
    close(fd);
    return hi;
}

std::vector<std::string> BuildEnv(const std::string &lib_dir) {
    std::vector<std::string> env;
    env.push_back("LD_LIBRARY_PATH=" + lib_dir);
    // ANDROID_* 带上时区数据、i18n 等运行时路径
    for (char **e = environ; e && *e; ++e) {
        if (std::strncmp(*e, "ANDROID_", 8) == 0 || std::strncmp(*e, "PATH=", 5) == 0) env.emplace_back(*e);
    }
    return env;
}

} // namespace

bool SpawnWorker(const std::string &lib_dir, int stderr_fd, SpawnedWorker *out, std::string *err, int status_fd) {
    int ctrl[2] = {-1, -1}, bridge[2] = {-1, -1}, event[2] = {-1, -1}, life[2] = {-1, -1};
    auto cleanup = [&] {
        for (int *p: {ctrl, bridge, event, life}) {
            CloseIf(p[0]);
            CloseIf(p[1]);
        }
    };
    if (socketpair(AF_UNIX, SOCK_STREAM | SOCK_CLOEXEC, 0, ctrl) != 0 ||
        socketpair(AF_UNIX, SOCK_STREAM | SOCK_CLOEXEC, 0, bridge) != 0 ||
        socketpair(AF_UNIX, SOCK_STREAM | SOCK_CLOEXEC, 0, event) != 0 ||
        pipe2(life, O_CLOEXEC) != 0) {
        *err = std::string("socketpair/pipe: ") + std::strerror(errno);
        cleanup();
        return false;
    }
    const int child[4] = {MoveHigh(ctrl[1]), MoveHigh(bridge[1]), MoveHigh(event[1]), MoveHigh(life[0])};
    ctrl[1] = bridge[1] = event[1] = life[0] = -1;
    auto close_child = [&] {
        for (int fd: child) {
            if (fd >= 0) close(fd);
        }
    };
    // stderr 与可选状态页源也挪到 ≥10 的副本：落在 0..7 会被前面的 addopen/adddup2 覆盖，或同号 dup2 留着 CLOEXEC
    int err_src = stderr_fd >= 0 ? fcntl(stderr_fd, F_DUPFD_CLOEXEC, 10) : -1;
    int status_src = status_fd >= 0 ? fcntl(status_fd, F_DUPFD_CLOEXEC, 10) : -1;
    for (int fd: child) {
        if (fd < 0 || (stderr_fd >= 0 && err_src < 0) || (status_fd >= 0 && status_src < 0)) {
            *err = "move fds failed";
            close_child();
            CloseIf(err_src);
            CloseIf(status_src);
            cleanup();
            return false;
        }
    }

    posix_spawn_file_actions_t fa;
    posix_spawn_file_actions_init(&fa);
    posix_spawn_file_actions_addopen(&fa, 0, "/dev/null", O_RDONLY, 0);
    posix_spawn_file_actions_addopen(&fa, 1, "/dev/null", O_WRONLY, 0);
    if (err_src >= 0) posix_spawn_file_actions_adddup2(&fa, err_src, 2);
    else posix_spawn_file_actions_addopen(&fa, 2, "/dev/null", O_WRONLY, 0);
    const int targets[4] = {wproto::kFdCtrl, wproto::kFdBridge, wproto::kFdEvent, wproto::kFdLifeline};
    for (int i = 0; i < 4; ++i) posix_spawn_file_actions_adddup2(&fa, child[i], targets[i]);
    if (status_src >= 0) posix_spawn_file_actions_adddup2(&fa, status_src, wproto::kFdStatus);

    posix_spawnattr_t attr;
    posix_spawnattr_init(&attr);
    // 清掉 ART 继承的屏蔽集与处理函数；bionic 对 sigdefault 里每个信号调 sigaction，失败即 _exit(127)，不能含 SIGKILL / SIGSTOP
    sigset_t empty, reset;
    sigemptyset(&empty);
    sigemptyset(&reset);
    for (int s = 1; s < 32; ++s) {
        if (s != SIGKILL && s != SIGSTOP) sigaddset(&reset, s);
    }
    posix_spawnattr_setsigmask(&attr, &empty);
    posix_spawnattr_setsigdefault(&attr, &reset);
    posix_spawnattr_setflags(&attr, POSIX_SPAWN_USEVFORK | POSIX_SPAWN_SETSIGMASK | POSIX_SPAWN_SETSIGDEF);

    const std::string exe = lib_dir + "/libmaacore_worker.so";
    std::vector<std::string> env = BuildEnv(lib_dir);
    std::vector<char *> envp;
    for (auto &s: env) envp.push_back(s.data());
    envp.push_back(nullptr);
    std::string arg1 = lib_dir;
    std::string arg2 = "--status-fd";
    char *argv[] = {
            const_cast<char *>(exe.c_str()),
            arg1.data(),
            status_src >= 0 ? arg2.data() : nullptr,
            nullptr,
    };

    pid_t pid = -1;
    const int rc = posix_spawn(&pid, exe.c_str(), &fa, &attr, argv, envp.data());
    posix_spawn_file_actions_destroy(&fa);
    posix_spawnattr_destroy(&attr);
    close_child();
    CloseIf(err_src);
    CloseIf(status_src);
    if (rc != 0) {
        *err = "posix_spawn " + exe + ": " + std::strerror(rc);
        cleanup();
        return false;
    }
    out->pid = pid;
    out->ctrl = ctrl[0];
    out->bridge = bridge[0];
    out->event = event[0];
    out->lifeline = life[1];
    return true;
}

void CloseWorkerFds(SpawnedWorker *w) {
    CloseIf(w->ctrl);
    CloseIf(w->bridge);
    CloseIf(w->event);
    CloseIf(w->lifeline);
}

} // namespace maameow::whost
