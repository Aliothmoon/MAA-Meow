// libmaacore_worker.so：MaaCore worker 的薄 main
// 纯 C、不依赖 libc++_shared：可执行文件及其 DT_NEEDED 都在全局作用域，带上 libc++_shared 会抢先解析 libMaaCore 的 std 符号
// 用法：libmaacore_worker.so <nativeLibraryDir>；fd 3..6 由宿主按 worker_proto.h 约定传入

#include <android/log.h>
#include <dirent.h>
#include <dlfcn.h>
#include <errno.h>
#include <fcntl.h>
#include <signal.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/stat.h>
#include <sys/syscall.h>
#include <unistd.h>

#define TAG "MaaWorker"
#define FIRST_FREE_FD 7
#define EXIT_LAUNCH_FAILED 90

#ifndef __NR_close_range
#define __NR_close_range 436
#endif

static void close_extra_fds(void) {
    if (syscall(__NR_close_range, FIRST_FREE_FD, ~0U, 0) == 0) return;
    DIR *d = opendir("/proc/self/fd");
    if (!d) return;
    const int self = dirfd(d);
    struct dirent *e;
    while ((e = readdir(d)) != NULL) {
        const int fd = atoi(e->d_name);
        if (fd >= FIRST_FREE_FD && fd != self) close(fd);
    }
    closedir(d);
}

static int fail(const char *what, const char *detail) {
    __android_log_print(ANDROID_LOG_ERROR, TAG, "%s: %s", what, detail ? detail : "");
    fprintf(stderr, "%s: %s\n", what, detail ? detail : "");
    return EXIT_LAUNCH_FAILED;
}

int main(int argc, char **argv) {
    // linker 启动时已读过它，之后的 dlopen 仍按它搜索；MaaCore fork 出的子进程不再继承
    unsetenv("LD_LIBRARY_PATH");
    close_extra_fds();
    // posix_spawn 的 dup2 会清掉 CLOEXEC；子进程继承了还活着，宿主就永远等不到这几条 socket 的 EOF
    for (int fd = 3; fd < FIRST_FREE_FD; ++fd) fcntl(fd, F_SETFD, FD_CLOEXEC);
    // 本地暂存只给 shell 自己用
    umask(077);
    signal(SIGPIPE, SIG_IGN);

    if (argc < 2) return fail("usage", "libmaacore_worker.so <nativeLibraryDir>");
    char path[4096];
    if (snprintf(path, sizeof(path), "%s/libmaaworker.so", argv[1]) >= (int) sizeof(path)) {
        return fail("path too long", argv[1]);
    }
    void *h = dlopen(path, RTLD_NOW | RTLD_LOCAL);
    if (!h) return fail("dlopen libmaaworker", dlerror());
    int (*entry)(const char *) = (int (*)(const char *)) dlsym(h, "MaaWorkerMain");
    if (!entry) return fail("dlsym MaaWorkerMain", dlerror());
    return entry(argv[1]);
}
