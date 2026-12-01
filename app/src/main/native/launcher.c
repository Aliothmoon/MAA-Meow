#include <android/log.h>
#include <errno.h>
#include <fcntl.h>
#include <grp.h>
#include <signal.h>
#include <stdarg.h>
#include <stdbool.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/stat.h>
#include <sys/types.h>
#include <sys/wait.h>
#include <unistd.h>

#define LOG_TAG "RootLauncher"
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO,  LOG_TAG, __VA_ARGS__)
#define LOGW(...) __android_log_print(ANDROID_LOG_WARN,  LOG_TAG, __VA_ARGS__)
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, LOG_TAG, __VA_ARGS__)

static const char *kAppProcessPath = "/system/bin/app_process";
static const uid_t kShellUid = 2000;
static const unsigned int kSigtermGraceSec = 7;
static const unsigned int kRecoveryTimeoutSec = 5;

static const gid_t kRequiredShellGids[] = {
        2000, /* shell           */
        1002, /* bluetooth       */
        1004, /* input           */
        1005, /* audio           */
        1007, /* log             */
        1011, /* adb             */
        1013, /* media           */
        1015, /* sdcard_rw       */
        1024, /* mtp             */
        1028, /* sdcard_r        */
        1065, /* reserved_disk   */
        1078, /* ext_data_rw     */
        1079, /* ext_obb_rw      */
        1096, /* update_engine_log */
        3001, /* net_bt_admin    */
        3002, /* net_bt          */
        3003, /* inet            */
        3006, /* net_bw_stats    */
        3007, /* net_bw_acct     */
        3009, /* readproc        */
        3010, /* wakelock        */
        3011, /* uhid            */
        3012, /* readtracefs     */
        3013, /* virtualmachine  */
};

typedef struct {
    const char *apk_path;
    const char *process_name;
    const char *starter_class;
    const char *token;
    const char *package_name;
    const char *service_class;
    const char *debug_name;
    const char *log_file;
    const char *recovery_file;
    const char *recovery_class;
    const char *recovery_socket;
    int uid;
} LauncherArgs;

static volatile sig_atomic_t g_sigterm = 0;
static volatile sig_atomic_t g_sigalrm = 0;

static void on_sigterm(int sig) {
    (void) sig;
    g_sigterm = 1;
}

static void on_sigalrm(int sig) {
    (void) sig;
    g_sigalrm = 1;
}

static void install_signal_handlers(void) {
    struct sigaction sa_term;
    memset(&sa_term, 0, sizeof(sa_term));
    sa_term.sa_handler = on_sigterm;
    sigemptyset(&sa_term.sa_mask);
    sigaction(SIGTERM, &sa_term, NULL);

    struct sigaction sa_alrm;
    memset(&sa_alrm, 0, sizeof(sa_alrm));
    sa_alrm.sa_handler = on_sigalrm;
    sigemptyset(&sa_alrm.sa_mask);
    sigaction(SIGALRM, &sa_alrm, NULL);
}

static void reset_signal_handlers(void) {
    signal(SIGTERM, SIG_DFL);
    signal(SIGALRM, SIG_DFL);
}

/* ── 文件日志 ── */

static int g_log_fd = -1;

static void flogf(const char *fmt, ...) {
    if (g_log_fd < 0) return;
    char buf[1024];
    va_list ap;
    va_start(ap, fmt);
    int n = vsnprintf(buf, sizeof(buf) - 1, fmt, ap);
    va_end(ap);
    if (n > 0) {
        size_t len = (size_t) n;
        if (len >= sizeof(buf) - 1) len = sizeof(buf) - 2;
        buf[len] = '\n';
        write(g_log_fd, buf, len + 1);
    }
}

/* 同时写 logcat 和文件 */
#define LOG_IF(level_macro, level, fmt, ...) \
    do { level_macro(fmt, ##__VA_ARGS__); flogf("[" level "] " fmt, ##__VA_ARGS__); } while(0)
#define LOGFI(...) LOG_IF(LOGI, "I", __VA_ARGS__)
#define LOGFW(...) LOG_IF(LOGW, "W", __VA_ARGS__)
#define LOGFE(...) LOG_IF(LOGE, "E", __VA_ARGS__)

/* ── 参数解析 ── */

static bool starts_with(const char *value, const char *prefix) {
    return strncmp(value, prefix, strlen(prefix)) == 0;
}

static bool parse_int(const char *value, int *out) {
    char *end_ptr = NULL;
    long parsed = strtol(value, &end_ptr, 10);
    if (value[0] == '\0' || end_ptr == value || *end_ptr != '\0') return false;
    *out = (int) parsed;
    return true;
}

static bool parse_args(int argc, char **argv, LauncherArgs *out) {
    memset(out, 0, sizeof(*out));
    out->uid = -1;

    for (int i = 1; i < argc; ++i) {
        if (starts_with(argv[i], "--apk=")) out->apk_path = argv[i] + 6;
        else if (starts_with(argv[i], "--process-name=")) out->process_name = argv[i] + 15;
        else if (starts_with(argv[i], "--starter-class=")) out->starter_class = argv[i] + 16;
        else if (starts_with(argv[i], "--token=")) out->token = argv[i] + 8;
        else if (starts_with(argv[i], "--package=")) out->package_name = argv[i] + 10;
        else if (starts_with(argv[i], "--class=")) out->service_class = argv[i] + 8;
        else if (starts_with(argv[i], "--debug-name=")) out->debug_name = argv[i] + 13;
        else if (starts_with(argv[i], "--log-file=")) out->log_file = argv[i] + 11;
        else if (starts_with(argv[i], "--recovery-file=")) out->recovery_file = argv[i] + 16;
        else if (starts_with(argv[i], "--recovery-class=")) out->recovery_class = argv[i] + 17;
        else if (starts_with(argv[i], "--recovery-socket=")) out->recovery_socket = argv[i] + 18;
        else if (starts_with(argv[i], "--uid=")) {
            if (!parse_int(argv[i] + 6, &out->uid)) {
                LOGE("Invalid uid: %s", argv[i] + 6);
                return false;
            }
        }
    }

    return out->apk_path != NULL
           && out->process_name != NULL
           && out->starter_class != NULL
           && out->token != NULL
           && out->package_name != NULL
           && out->service_class != NULL
           && out->uid >= 0;
}

/* ── exec app_process ── */

static char *format_arg(const char *prefix, const char *value) {
    size_t size = strlen(prefix) + strlen(value) + 1;
    char *out = (char *) malloc(size);
    if (out == NULL) {
        LOGE("malloc failed: %s", strerror(errno));
        return NULL;
    }
    snprintf(out, size, "%s%s", prefix, value);
    return out;
}

static char *format_recovery_name(const char *process_name) {
    static const char *kSuffix = "_recovery";
    size_t size = strlen(process_name) + strlen(kSuffix) + 1;
    char *out = (char *) malloc(size);
    if (out == NULL) {
        LOGE("malloc failed: %s", strerror(errno));
        return NULL;
    }
    snprintf(out, size, "%s%s", process_name, kSuffix);
    return out;
}

/* 是否与 init 同一挂载命名空间：Root 拉起经 nsenter 进 init 的，与 Shizuku 一致；shell 身份读不到 init 的 */
static void log_mount_ns(void) {
    char self[64] = {0};
    char init[64] = {0};
    if (readlink("/proc/self/ns/mnt", self, sizeof(self) - 1) < 0) {
        LOGFW("readlink self mnt ns failed: %s", strerror(errno));
        return;
    }
    if (readlink("/proc/1/ns/mnt", init, sizeof(init) - 1) < 0) {
        LOGFI("mnt ns: self=%s init=unreadable", self);
        return;
    }
    LOGFI("mnt ns: self=%s same_as_init=%s", self, strcmp(self, init) == 0 ? "yes" : "no");
}

/* 清掉继承的链接器变量，避免 app_process 错载 libc++ */
static void sanitize_linker_env(void) {
    static const char *const kVars[] = {"LD_LIBRARY_PATH", "LD_PRELOAD"};
    for (size_t i = 0; i < sizeof(kVars) / sizeof(kVars[0]); ++i) {
        const char *val = getenv(kVars[i]);
        if (val == NULL) continue;
        if (val[0] != '\0') {
            LOGFI("clearing inherited %s=%s before exec", kVars[i], val);
        }
        unsetenv(kVars[i]);
    }
}

static void exec_app_process(const LauncherArgs *args) {
    char uid_text[32];
    char *nice_name_arg = NULL, *token_arg = NULL, *package_arg = NULL;
    char *service_arg = NULL, *uid_arg = NULL, *debug_arg = NULL;
    char *exec_args[11];
    size_t index = 0;

    snprintf(uid_text, sizeof(uid_text), "%d", args->uid);

    nice_name_arg = format_arg("--nice-name=", args->process_name);
    token_arg = format_arg("--token=", args->token);
    package_arg = format_arg("--package=", args->package_name);
    service_arg = format_arg("--class=", args->service_class);
    uid_arg = format_arg("--uid=", uid_text);
    if (args->debug_name != NULL)
        debug_arg = format_arg("--debug-name=", args->debug_name);

    if (!nice_name_arg || !token_arg || !package_arg || !service_arg || !uid_arg
        || (args->debug_name != NULL && !debug_arg)) {
        free(nice_name_arg);
        free(token_arg);
        free(package_arg);
        free(service_arg);
        free(uid_arg);
        free(debug_arg);
        exit(1);
    }

    if (setenv("CLASSPATH", args->apk_path, 1) != 0) {
        LOGFE("setenv(CLASSPATH) failed: %s", strerror(errno));
        exit(1);
    }

    exec_args[index++] = (char *) kAppProcessPath;
    exec_args[index++] = (char *) "/system/bin";
    exec_args[index++] = nice_name_arg;
    exec_args[index++] = (char *) args->starter_class;
    exec_args[index++] = token_arg;
    exec_args[index++] = package_arg;
    exec_args[index++] = service_arg;
    exec_args[index++] = uid_arg;
    if (debug_arg != NULL) exec_args[index++] = debug_arg;
    exec_args[index] = NULL;

    sanitize_linker_env();

    LOGFI("execv: %s CLASSPATH=%s nice-name=%s",
          kAppProcessPath, args->apk_path, args->process_name);

    /* 把 stderr 重定向到日志文件，捕获 Java 侧的异常和 System.err 输出 */
    if (g_log_fd >= 0) {
        dup2(g_log_fd, STDERR_FILENO);
    }

    execv(kAppProcessPath, exec_args);
    LOGE("execv(%s) failed: %s", kAppProcessPath, strerror(errno));
    free(nice_name_arg);
    free(token_arg);
    free(package_arg);
    free(service_arg);
    free(uid_arg);
    free(debug_arg);
    exit(1);
}

static void exec_recovery_runner(const LauncherArgs *args, pid_t dead_pid) {
    char pid_text[32];
    snprintf(pid_text, sizeof(pid_text), "%d", (int) dead_pid);

    char *recovery_name = format_recovery_name(args->process_name);
    char *nice_name_arg = recovery_name ? format_arg("--nice-name=", recovery_name) : NULL;
    char *file_arg = format_arg("--file=", args->recovery_file);
    char *socket_arg = format_arg("--socket=", args->recovery_socket);
    char *pid_arg = format_arg("--dead-pid=", pid_text);
    free(recovery_name);

    if (!nice_name_arg || !file_arg || !socket_arg || !pid_arg) {
        free(nice_name_arg);
        free(file_arg);
        free(socket_arg);
        free(pid_arg);
        _exit(1);
    }

    if (setenv("CLASSPATH", args->apk_path, 1) != 0) {
        LOGFE("recovery setenv(CLASSPATH) failed: %s", strerror(errno));
        _exit(1);
    }

    char *exec_args[8];
    size_t index = 0;
    exec_args[index++] = (char *) kAppProcessPath;
    exec_args[index++] = (char *) "/system/bin";
    exec_args[index++] = nice_name_arg;
    exec_args[index++] = (char *) args->recovery_class;
    exec_args[index++] = file_arg;
    exec_args[index++] = socket_arg;
    exec_args[index++] = pid_arg;
    exec_args[index] = NULL;

    sanitize_linker_env();

    if (g_log_fd >= 0) {
        dup2(g_log_fd, STDERR_FILENO);
    }

    execv(kAppProcessPath, exec_args);
    LOGE("recovery execv(%s) failed: %s", kAppProcessPath, strerror(errno));
    _exit(1);
}

static void demote_to_shell(void);
static void run_recovery_if_needed(const LauncherArgs *args, pid_t dead_pid);

/* ── main ── */

int main(int argc, char **argv) {
    LauncherArgs args = {0};

    if (!parse_args(argc, argv, &args)) {
        LOGE("Missing required launcher args");
        return 1;
    }

    /* 以 root 身份打开日志文件（demote 之后 fd 依然有效），O_NOFOLLOW 防符号链接覆盖 */
    if (args.log_file != NULL) {
        g_log_fd = open(args.log_file, O_WRONLY | O_CREAT | O_TRUNC | O_NOFOLLOW | O_CLOEXEC, 0644);
        if (g_log_fd < 0) {
            LOGW("Cannot open log file %s: %s", args.log_file, strerror(errno));
        } else {
            /* 确保 app 进程可读 */
            fchmod(g_log_fd, 0644);
        }
    }

    LOGFI("launcher start: apk=%s uid=%d", args.apk_path, args.uid);
    log_mount_ns();
    install_signal_handlers();

    /* 始终 fork：Shizuku newProcess 在 App 死亡时会对其追踪的进程发 SIGTERM，
       ART 收到信号直接退出不跑 shutdown hook；让 launcher 承受信号，
       服务子进程靠 binder 死亡回调自行清理，异常暴毙留有恢复日志时再由 launcher 拉一次性回收 */
    pid_t child = fork();
    if (child < 0) {
        LOGFE("fork failed: %s", strerror(errno));
        return 1;
    }

    if (child == 0) {
        reset_signal_handlers();
        demote_to_shell();
        exec_app_process(&args);
        _exit(1);
    }

    int status = 0;
    bool sigterm_armed = false;
    while (true) {
        pid_t ret = waitpid(child, &status, 0);
        if (ret == child) {
            break;
        }
        if (ret < 0 && errno == EINTR) {
            if (g_sigalrm) {
                LOGFW("grace timeout waiting for child after SIGTERM, exiting");
                return 1;
            }
            if (g_sigterm && !sigterm_armed) {
                sigterm_armed = true;
                LOGFI("SIGTERM received, waiting up to %us for child exit", kSigtermGraceSec);
                alarm(kSigtermGraceSec);
            }
            continue;
        }
        LOGFE("waitpid(child) failed: %s", strerror(errno));
        return 1;
    }
    alarm(0);

    run_recovery_if_needed(&args, child);

    if (WIFEXITED(status) && WEXITSTATUS(status) == 0) {
        LOGFI("child exited cleanly");
        return 0;
    }

    LOGFE("child exited with status=%d", status);
    return 1;
}

static void demote_to_shell(void) {
    /* 已是 shell 身份（Shizuku adb 模式）：非 root 下 setgroups 会 EPERM，跳过降权 */
    if (getuid() == kShellUid) {
        LOGFI("already shell uid, skip demotion");
        return;
    }

    static const size_t kGidCount =
            sizeof(kRequiredShellGids) / sizeof(kRequiredShellGids[0]);

    int sg_ret = setgroups((int) kGidCount, kRequiredShellGids);
    if (sg_ret != 0) {
        LOGFW("setgroups(%zu gids) failed: %s — continuing", kGidCount, strerror(errno));
    } else {
        LOGFI("setgroups(%zu gids): ok", kGidCount);
    }

    if (setresgid(kShellUid, kShellUid, kShellUid) != 0) {
        LOGFE("setresgid(%u) failed: %s", (unsigned) kShellUid, strerror(errno));
        _exit(1);
    }
    LOGFI("setresgid(%u): ok", (unsigned) kShellUid);

    if (setresuid(kShellUid, kShellUid, kShellUid) != 0) {
        LOGFE("setresuid(%u) failed: %s", (unsigned) kShellUid, strerror(errno));
        _exit(1);
    }
    if (getuid() != kShellUid || geteuid() != kShellUid) {
        LOGFE("uid assertion failed after demotion: uid=%u euid=%u",
              (unsigned) getuid(), (unsigned) geteuid());
        _exit(2);
    }
    LOGFI("setresuid(%u): ok — exec app_process", (unsigned) kShellUid);
}

/* 日志属于刚退出子进程或无主残余才拉回收，启动即败快速跳过 */
static bool journal_matches_dead_pid(const char *path, pid_t dead_pid) {
    int fd = open(path, O_RDONLY | O_CLOEXEC);
    if (fd < 0) {
        return false;
    }
    char buf[4096];
    ssize_t n = read(fd, buf, sizeof(buf) - 1);
    close(fd);
    if (n <= 0) {
        return false;
    }
    buf[n] = '\0';
    /* 超 4KB 保守放行 */
    if ((size_t) n >= sizeof(buf) - 1) {
        return true;
    }

    const char *needle = "\"ownerPid\":";
    const char *pos = strstr(buf, needle);
    if (pos == NULL) {
        return true;
    }
    pos += strlen(needle);
    while (*pos == ' ' || *pos == '\t') pos++;
    char *end = NULL;
    long owner = strtol(pos, &end, 10);
    if (end == pos) {
        return true;
    }
    return owner == 0 || owner == (long) dead_pid;
}

static void run_recovery_if_needed(const LauncherArgs *args, pid_t dead_pid) {
    if (args->recovery_file == NULL
        || args->recovery_class == NULL
        || args->recovery_socket == NULL) {
        return;
    }
    if (access(args->recovery_file, F_OK) != 0) {
        return;
    }
    if (!journal_matches_dead_pid(args->recovery_file, dead_pid)) {
        LOGFI("recovery journal belongs to another owner, skip for dead pid=%d", (int) dead_pid);
        return;
    }

    LOGFI("dirty recovery journal detected (%s), spawning one-shot recovery for dead pid=%d",
          args->recovery_file, (int) dead_pid);

    pid_t recovery_pid = fork();
    if (recovery_pid < 0) {
        LOGFE("recovery fork failed: %s", strerror(errno));
        return;
    }
    if (recovery_pid == 0) {
        reset_signal_handlers();
        demote_to_shell();
        exec_recovery_runner(args, dead_pid);
        _exit(1);
    }

    g_sigalrm = 0;
    alarm(kRecoveryTimeoutSec);
    int rstatus = 0;
    bool reaped = false;
    while (true) {
        pid_t ret = waitpid(recovery_pid, &rstatus, 0);
        if (ret == recovery_pid) {
            reaped = true;
            break;
        }
        if (ret < 0 && errno == EINTR) {
            if (g_sigalrm) {
                LOGFW("recovery pid=%d timed out after %us, sending SIGKILL",
                      (int) recovery_pid, kRecoveryTimeoutSec);
                kill(recovery_pid, SIGKILL);
                while (true) {
                    pid_t kret = waitpid(recovery_pid, &rstatus, 0);
                    if (kret == recovery_pid) {
                        reaped = true;
                        break;
                    }
                    if (kret < 0 && errno == EINTR) continue;
                    break;
                }
                break;
            }
            /* 回收窗口内忽略重复 SIGTERM */
            continue;
        }
        LOGFW("waitpid(recovery) failed: %s", strerror(errno));
        break;
    }
    alarm(0);

    if (reaped && WIFEXITED(rstatus) && WEXITSTATUS(rstatus) == 0) {
        LOGFI("one-shot recovery completed cleanly");
    } else if (reaped) {
        LOGFW("one-shot recovery exited with status=%d", rstatus);
    } else {
        LOGFW("one-shot recovery exit status unknown (waitpid did not reap)");
    }
}
