#include "meowlog.h"

#include <android/log.h>
#include <atomic>
#include <cerrno>
#include <cstdint>
#include <cstdio>
#include <cstring>
#include <ctime>
#include <dlfcn.h>
#include <elf.h>
#include <fcntl.h>
#include <jni.h>
#include <pthread.h>
#include <sys/stat.h>
#include <sys/system_properties.h>
#include <sys/uio.h>
#include <unistd.h>

namespace meowlog {

namespace {

enum Mode : int {
    MODE_NONE = 0,
    MODE_STDERR = 1,
    MODE_PATH = 2,
    MODE_RING = 3,
};

constexpr int kMaxPathFilesCap = 32;
constexpr int kMaxRingSlots = 16;
constexpr size_t kMaxTagBytes = 96;
constexpr int64_t kStderrMaxBytes = 512 * 1024;

using SetLoggerFn = void (*)(__android_logger_function);
using LogdLoggerFn = void (*)(const struct __android_log_message *);

std::atomic<int> g_log_fd{-1};
std::atomic<int> g_mode{MODE_NONE};
std::atomic<int32_t> g_min_prio{ANDROID_LOG_WARN};
std::atomic<int32_t> g_tz_offset_sec{0};
std::atomic<int64_t> g_written{0};
std::atomic<int64_t> g_max_segment_bytes{0};
std::atomic<bool> g_rotating{false};
std::atomic<bool> g_hooked{false};

std::atomic<LogdLoggerFn> g_logd_logger{nullptr};

pthread_mutex_t g_config_mu = PTHREAD_MUTEX_INITIALIZER;

struct MutexGuard {
    pthread_mutex_t *mu;
    explicit MutexGuard(pthread_mutex_t &m) : mu(&m) { pthread_mutex_lock(mu); }
    ~MutexGuard() { pthread_mutex_unlock(mu); }
    MutexGuard(const MutexGuard &) = delete;
    MutexGuard &operator=(const MutexGuard &) = delete;
};
char g_dir[384] = {};
char g_base[64] = {};
char g_ext[16] = {};
int g_max_files = 1;

int g_ring_fds[kMaxRingSlots] = {
    -1, -1, -1, -1, -1, -1, -1, -1,
    -1, -1, -1, -1, -1, -1, -1, -1,
};
int g_ring_count = 0;
int g_ring_idx = 0;

struct StackWriter {
    char *buf;
    size_t cap;
    size_t pos;

    void put_char(char c) {
        if (pos < cap) buf[pos++] = c;
    }

    void put_str(const char *s, size_t len) {
        if (!s || len == 0 || pos >= cap) return;
        size_t n = (cap - pos < len) ? (cap - pos) : len;
        std::memcpy(buf + pos, s, n);
        pos += n;
    }

    void put_cstr(const char *s) {
        if (!s) return;
        put_str(s, std::strlen(s));
    }

    void put_2d(int v) {
        if (v < 0) v = 0;
        if (v > 99) v %= 100;
        put_char(static_cast<char>('0' + (v / 10)));
        put_char(static_cast<char>('0' + (v % 10)));
    }

    void put_3d(int v) {
        if (v < 0) v = 0;
        if (v > 999) v %= 1000;
        put_char(static_cast<char>('0' + (v / 100)));
        put_char(static_cast<char>('0' + ((v / 10) % 10)));
        put_char(static_cast<char>('0' + (v % 10)));
    }

    void put_4d(int v) {
        if (v < 0) v = 0;
        if (v > 9999) v %= 10000;
        put_char(static_cast<char>('0' + (v / 1000)));
        put_char(static_cast<char>('0' + ((v / 100) % 10)));
        put_char(static_cast<char>('0' + ((v / 10) % 10)));
        put_char(static_cast<char>('0' + (v % 10)));
    }

    void put_int(int64_t v) {
        if (v < 0) {
            put_char('-');
            v = -v;
        }
        char tmp[24];
        size_t n = 0;
        do {
            tmp[n++] = static_cast<char>('0' + (v % 10));
            v /= 10;
        } while (v > 0 && n < sizeof(tmp));
        while (n > 0) {
            put_char(tmp[--n]);
        }
    }
};

const char *level_name(int prio) {
    switch (prio) {
        case ANDROID_LOG_VERBOSE: return "VERBOSE";
        case ANDROID_LOG_DEBUG:   return "DEBUG";
        case ANDROID_LOG_INFO:    return "INFO";
        case ANDROID_LOG_WARN:    return "WARN";
        case ANDROID_LOG_ERROR:   return "ERROR";
        case ANDROID_LOG_FATAL:   return "FATAL";
        default:                  return "INFO";
    }
}

char buffer_char(int buf_id) {
    switch (buf_id) {
        case LOG_ID_MAIN:   return 'M';
        case LOG_ID_SYSTEM: return 'S';
        case LOG_ID_CRASH:  return 'C';
        case LOG_ID_RADIO:  return 'R';
        default:            return 'D';
    }
}

size_t format_header(char *out, size_t cap, int buf_id, int prio, const char *tag, size_t tag_len) {
    struct timespec ts{};
    clock_gettime(CLOCK_REALTIME, &ts);
    int64_t local_sec = static_cast<int64_t>(ts.tv_sec) +
                        static_cast<int64_t>(g_tz_offset_sec.load(std::memory_order_relaxed));

    int64_t days = local_sec / 86400;
    int64_t rem = local_sec % 86400;
    if (rem < 0) {
        rem += 86400;
        days -= 1;
    }
    int hour = static_cast<int>(rem / 3600);
    int minute = static_cast<int>((rem % 3600) / 60);
    int second = static_cast<int>(rem % 60);
    int millis = static_cast<int>(ts.tv_nsec / 1000000);

    // 纯整数算日期，避免 localtime_r 锁与堆分配
    int64_t z = days + 719468;
    int64_t era = (z >= 0 ? z : z - 146096) / 146097;
    uint32_t doe = static_cast<uint32_t>(z - era * 146097);
    uint32_t yoe = (doe - doe / 1460 + doe / 36524 - doe / 146096) / 365;
    int64_t y = static_cast<int64_t>(yoe) + era * 400;
    uint32_t doy = doe - (365 * yoe + yoe / 4 - yoe / 100);
    uint32_t mp = (5 * doy + 2) / 153;
    uint32_t d = doy - (153 * mp + 2) / 5 + 1;
    uint32_t m = mp < 10 ? mp + 3 : mp - 9;
    y += (m <= 2);

    StackWriter w{out, cap, 0};
    w.put_char('[');
    w.put_4d(static_cast<int>(y));
    w.put_char('-');
    w.put_2d(static_cast<int>(m));
    w.put_char('-');
    w.put_2d(static_cast<int>(d));
    w.put_char(' ');
    w.put_2d(hour);
    w.put_char(':');
    w.put_2d(minute);
    w.put_char(':');
    w.put_2d(second);
    w.put_char('.');
    w.put_3d(millis);
    w.put_cstr("] [");
    w.put_cstr(level_name(prio));
    w.put_cstr("] [");
    w.put_char(buffer_char(buf_id));
    w.put_char(' ');
    w.put_int(static_cast<int64_t>(getpid()));
    w.put_char('/');
    w.put_int(static_cast<int64_t>(gettid()));
    w.put_cstr("] [");

    const char *safe_tag = (tag && tag_len > 0) ? tag : "NoTag";
    size_t safe_len = (tag && tag_len > 0) ? tag_len : 5;
    if (safe_len > kMaxTagBytes) safe_len = kMaxTagBytes;
    w.put_str(safe_tag, safe_len);
    w.put_cstr("] ");
    return w.pos;
}

void build_segment_path(char *out, size_t cap, int index) {
    if (index <= 0) {
        std::snprintf(out, cap, "%s/%s.%s", g_dir, g_base, g_ext);
    } else {
        std::snprintf(out, cap, "%s/%s.%d.%s", g_dir, g_base, index, g_ext);
    }
}

void ensure_dir_exists(const char *path) {
    if (!path || path[0] == '\0') return;
    char tmp[384];
    size_t len = std::strlen(path);
    if (len >= sizeof(tmp)) return;
    std::memcpy(tmp, path, len + 1);
    for (size_t i = 1; i < len; ++i) {
        if (tmp[i] == '/') {
            tmp[i] = '\0';
            mkdir(tmp, 0755);
            tmp[i] = '/';
        }
    }
    mkdir(tmp, 0755);
}

int dup_above_stdio(int src_fd) {
    if (src_fd < 0) return -1;
    return fcntl(src_fd, F_DUPFD_CLOEXEC, 3);
}

bool replace_fd_cloexec(int src_fd, int dst_fd) {
    if (src_fd < 0 || dst_fd < 0) return false;
    if (src_fd == dst_fd) return true;
    int rc;
    do {
        rc = dup3(src_fd, dst_fd, O_CLOEXEC);
    } while (rc < 0 && errno == EINTR);
    return rc >= 0;
}

void rotate_path_mode(int active_fd) {
    if (g_dir[0] == '\0' || g_base[0] == '\0' || g_ext[0] == '\0') return;
    char src[512];
    char dst[512];

    if (g_max_files > 1) {
        build_segment_path(dst, sizeof(dst), g_max_files - 1);
        unlink(dst);
        for (int i = g_max_files - 2; i >= 1; --i) {
            build_segment_path(src, sizeof(src), i);
            build_segment_path(dst, sizeof(dst), i + 1);
            rename(src, dst);
        }
        build_segment_path(src, sizeof(src), 0);
        build_segment_path(dst, sizeof(dst), 1);
        rename(src, dst);
    } else {
        build_segment_path(src, sizeof(src), 0);
    }

    int new_fd = open(src, O_WRONLY | O_CREAT | O_TRUNC | O_APPEND | O_CLOEXEC, 0644);
    if (new_fd >= 0) {
        if (replace_fd_cloexec(new_fd, active_fd)) {
            g_written.store(0, std::memory_order_relaxed);
        }
        close(new_fd);
    }
}

void rotate_ring_mode(int active_fd) {
    if (g_ring_count <= 1) {
        if (g_ring_count == 1 && g_ring_fds[0] >= 0) {
            ftruncate(g_ring_fds[0], 0);
            lseek(g_ring_fds[0], 0, SEEK_SET);
            g_written.store(0, std::memory_order_relaxed);
        }
        return;
    }
    int next_idx = (g_ring_idx + 1) % g_ring_count;
    int next_fd = g_ring_fds[next_idx];
    if (next_fd < 0) return;

    ftruncate(next_fd, 0);
    lseek(next_fd, 0, SEEK_SET);
    if (replace_fd_cloexec(next_fd, active_fd)) {
        g_ring_idx = next_idx;
        g_written.store(0, std::memory_order_relaxed);
    }
}

void maybe_rotate() {
    int64_t limit = g_max_segment_bytes.load(std::memory_order_relaxed);
    if (limit <= 0) return;
    if (g_written.load(std::memory_order_relaxed) < limit) return;
    int mode = g_mode.load(std::memory_order_acquire);
    if (mode != MODE_PATH && mode != MODE_RING) return;

    // CAS 抢占轮转，不阻塞其他写线程
    if (g_rotating.exchange(true, std::memory_order_acq_rel)) return;

    int active_fd = g_log_fd.load(std::memory_order_acquire);
    if (active_fd >= 0 && g_written.load(std::memory_order_relaxed) >= limit) {
        mode = g_mode.load(std::memory_order_acquire);
        if (mode == MODE_PATH) {
            rotate_path_mode(active_fd);
        } else if (mode == MODE_RING) {
            rotate_ring_mode(active_fd);
        }
    }
    g_rotating.store(false, std::memory_order_release);
}

void write_formatted(int buf_id, int prio, const char *tag, size_t tag_len, const char *msg, size_t msg_len) {
    int fd = g_log_fd.load(std::memory_order_acquire);
    if (fd < 0) return;
    int64_t limit = g_max_segment_bytes.load(std::memory_order_relaxed);
    if (g_mode.load(std::memory_order_acquire) == MODE_STDERR &&
        limit > 0 && g_written.load(std::memory_order_relaxed) >= limit) {
        return;
    }

    constexpr size_t kInlineBufCap = 4352;
    char buf[kInlineBufCap];
    size_t hdr_len = format_header(buf, 208, buf_id, prio, tag, tag_len);

    const char *safe_msg = msg ? msg : "";
    size_t safe_len = msg ? msg_len : 0;
    bool need_nl = (safe_len == 0 || safe_msg[safe_len - 1] != '\n');

    ssize_t n;
    // sdcardfs 上 writev 不触发 inotify，常规行拼入栈缓冲走单次 write
    if (safe_len <= kInlineBufCap - hdr_len - (need_nl ? 1 : 0)) {
        if (safe_len > 0) {
            std::memcpy(buf + hdr_len, safe_msg, safe_len);
        }
        size_t out_len = hdr_len + safe_len;
        if (need_nl) {
            buf[out_len++] = '\n';
        }
        do {
            n = write(fd, buf, out_len);
        } while (n < 0 && errno == EINTR);
    } else {
        struct iovec iov[3];
        int iov_cnt = 0;
        iov[iov_cnt++] = {buf, hdr_len};
        if (safe_len > 0) {
            iov[iov_cnt++] = {const_cast<char *>(safe_msg), safe_len};
        }
        static const char kNewline = '\n';
        if (need_nl) {
            iov[iov_cnt++] = {const_cast<char *>(&kNewline), 1};
        }
        do {
            n = writev(fd, iov, iov_cnt);
        } while (n < 0 && errno == EINTR);
    }

    if (n > 0) {
        int64_t total = g_written.fetch_add(n, std::memory_order_relaxed) + n;
        if (limit > 0 && total >= limit) {
            maybe_rotate();
        }
    }
}

void meow_liblog_callback(const struct __android_log_message *m) {
    if (!m) return;
    int saved_errno = errno;
    if (m->priority >= g_min_prio.load(std::memory_order_relaxed) &&
        g_log_fd.load(std::memory_order_acquire) >= 0) {
        size_t tag_len = m->tag ? std::strlen(m->tag) : 0;
        size_t msg_len = m->message ? std::strlen(m->message) : 0;
        write_formatted(m->buffer_id, m->priority, m->tag, tag_len, m->message, msg_len);
    }
    errno = saved_errno;

    LogdLoggerFn orig = g_logd_logger.load(std::memory_order_acquire);
    if (orig) {
        orig(m);
    }
}

// Native Bridge 下注册全局 liblog 回调会让无转译 TLS 的宿主线程崩溃
const char *native_bridge_reason(const void *set_logger_sym) {
    Dl_info info{};
    if (dladdr(set_logger_sym, &info) != 0 && info.dli_fname) {
        if (std::strstr(info.dli_fname, "/nb/") != nullptr ||
            std::strstr(info.dli_fname, "/arm64/") != nullptr ||
            std::strstr(info.dli_fname, "/arm/") != nullptr) {
            return "dladdr";
        }
    }

#if defined(__aarch64__) || defined(__arm__)
    // 未开 bridge 直接返回，避免真机读 /proc/self/exe (zygote_exec)
    char nb[PROP_VALUE_MAX] = {};
    if (__system_property_get("ro.dalvik.vm.native.bridge", nb) <= 0 ||
        (nb[0] == '0' && nb[1] == '\0')) {
        return nullptr;
    }

    int fd = open("/proc/self/exe", O_RDONLY | O_CLOEXEC);
    if (fd >= 0) {
        unsigned char hdr[20] = {};
        ssize_t n = read(fd, hdr, sizeof(hdr));
        close(fd);
        if (n == static_cast<ssize_t>(sizeof(hdr)) &&
            hdr[0] == 0x7f && hdr[1] == 'E' && hdr[2] == 'L' && hdr[3] == 'F') {
            uint16_t e_machine = static_cast<uint16_t>(hdr[18]) |
                                 (static_cast<uint16_t>(hdr[19]) << 8);
#if defined(__aarch64__)
            if (e_machine != EM_AARCH64) return "exe";
#elif defined(__arm__)
            if (e_machine != EM_ARM) return "exe";
#endif
        }
    }
#endif
    return nullptr;
}

using SetMinPriorityFn = int32_t (*)(int32_t);
using IsLoggableFn = int (*)(int, const char *, int);

SetMinPriorityFn g_set_min_priority = nullptr;
IsLoggableFn g_is_loggable = nullptr;
bool g_liblog_min_set = false;

bool install_liblog_hook_locked() {
    if (g_hooked.load(std::memory_order_acquire)) return true;

    auto set_logger = reinterpret_cast<SetLoggerFn>(dlsym(RTLD_DEFAULT, "__android_log_set_logger"));
    auto logd_logger = reinterpret_cast<LogdLoggerFn>(dlsym(RTLD_DEFAULT, "__android_log_logd_logger"));
    if (!set_logger || !logd_logger) {
        return false;
    }
    if (const char *reason = native_bridge_reason(reinterpret_cast<const void *>(set_logger))) {
        static bool warned = false;
        if (!warned) {
            warned = true;
            __android_log_print(ANDROID_LOG_WARN, "MeowLog",
                                "native bridge detected (%s), skipping __android_log_set_logger hook",
                                reason);
        }
        return false;
    }
    g_logd_logger.store(logd_logger, std::memory_order_release);
    g_set_min_priority = reinterpret_cast<SetMinPriorityFn>(
        dlsym(RTLD_DEFAULT, "__android_log_set_minimum_priority"));
    g_is_loggable = reinterpret_cast<IsLoggableFn>(dlsym(RTLD_DEFAULT, "__android_log_is_loggable"));
    set_logger(&meow_liblog_callback);
    g_hooked.store(true, std::memory_order_release);
    return true;
}

// 厂商 log.tag（OriginOS 为 E）在 liblog 入口就丢日志，到不了 hook；被挡时才下调进程门槛，其余机型不动
void sync_liblog_min_priority_locked(int32_t prio) {
    if (!g_set_min_priority || !g_is_loggable) return;
    if (!g_liblog_min_set && g_is_loggable(prio, "MeowLog", ANDROID_LOG_VERBOSE)) return;
    g_set_min_priority(prio);
    g_liblog_min_set = true;
}

void acquire_rotation_barrier() {
    while (g_rotating.exchange(true, std::memory_order_acq_rel)) {
        struct timespec ts{0, 1000000};
        nanosleep(&ts, nullptr);
    }
}

void close_ring_fds_locked() {
    for (int i = 0; i < g_ring_count; ++i) {
        if (g_ring_fds[i] >= 0) {
            close(g_ring_fds[i]);
            g_ring_fds[i] = -1;
        }
    }
    g_ring_count = 0;
    g_ring_idx = 0;
}

int64_t fd_size(int fd) {
    struct stat st{};
    if (fd >= 0 && fstat(fd, &st) == 0 && st.st_size > 0) {
        return static_cast<int64_t>(st.st_size);
    }
    return 0;
}

}  // namespace

bool InitPath(const char *dir, const char *base, const char *ext,
              int64_t max_segment_bytes, int max_files,
              int32_t min_priority, int32_t tz_offset_sec, bool install_hook) {
    if (!dir || !base || !ext || dir[0] == '\0' || base[0] == '\0' || ext[0] == '\0') {
        return false;
    }
    if (std::strlen(dir) >= sizeof(g_dir) ||
        std::strlen(base) >= sizeof(g_base) ||
        std::strlen(ext) >= sizeof(g_ext)) {
        return false;
    }

    MutexGuard lock(g_config_mu);
    ensure_dir_exists(dir);

    char path[512];
    std::snprintf(path, sizeof(path), "%s/%s.%s", dir, base, ext);
    int opened = open(path, O_WRONLY | O_CREAT | O_APPEND | O_CLOEXEC, 0644);
    if (opened < 0) return false;

    int slot = dup_above_stdio(opened);
    close(opened);
    if (slot < 0) return false;

    acquire_rotation_barrier();
    close_ring_fds_locked();

    std::strcpy(g_dir, dir);
    std::strcpy(g_base, base);
    std::strcpy(g_ext, ext);
    g_max_files = (max_files < 1) ? 1 : (max_files > kMaxPathFilesCap ? kMaxPathFilesCap : max_files);
    g_max_segment_bytes.store(max_segment_bytes, std::memory_order_relaxed);
    g_min_prio.store(min_priority, std::memory_order_relaxed);
    g_tz_offset_sec.store(tz_offset_sec, std::memory_order_relaxed);
    g_written.store(fd_size(slot), std::memory_order_relaxed);

    int cur = g_log_fd.load(std::memory_order_acquire);
    if (cur >= 0) {
        replace_fd_cloexec(slot, cur);
        close(slot);
    } else {
        g_log_fd.store(slot, std::memory_order_release);
    }
    g_mode.store(MODE_PATH, std::memory_order_release);
    g_rotating.store(false, std::memory_order_release);

    if (install_hook) {
        install_liblog_hook_locked();
    }
    sync_liblog_min_priority_locked(min_priority);
    return true;
}

bool InitFromStderr(int32_t min_priority, int32_t tz_offset_sec, bool install_hook) {
    MutexGuard lock(g_config_mu);

    int duped = dup_above_stdio(STDERR_FILENO);
    if (duped < 0) return false;

    acquire_rotation_barrier();
    close_ring_fds_locked();
    g_max_segment_bytes.store(kStderrMaxBytes, std::memory_order_relaxed);
    g_min_prio.store(min_priority, std::memory_order_relaxed);
    g_tz_offset_sec.store(tz_offset_sec, std::memory_order_relaxed);
    g_written.store(fd_size(duped), std::memory_order_relaxed);

    int cur = g_log_fd.load(std::memory_order_acquire);
    if (cur >= 0) {
        replace_fd_cloexec(duped, cur);
        close(duped);
    } else {
        g_log_fd.store(duped, std::memory_order_release);
    }
    g_mode.store(MODE_STDERR, std::memory_order_release);
    g_rotating.store(false, std::memory_order_release);

    if (install_hook) {
        install_liblog_hook_locked();
    }
    sync_liblog_min_priority_locked(min_priority);
    return true;
}

bool AttachFdRing(const int *fds, int count, int64_t max_segment_bytes,
                  int32_t min_priority, int32_t tz_offset_sec, bool install_hook) {
    if (!fds || count <= 0) return false;
    if (count > kMaxRingSlots) count = kMaxRingSlots;

    int duped[kMaxRingSlots];
    for (int i = 0; i < count; ++i) {
        duped[i] = dup_above_stdio(fds[i]);
        if (duped[i] < 0) {
            for (int j = 0; j < i; ++j) close(duped[j]);
            return false;
        }
    }

    MutexGuard lock(g_config_mu);
    acquire_rotation_barrier();

    close_ring_fds_locked();
    for (int i = 0; i < count; ++i) {
        g_ring_fds[i] = duped[i];
    }
    g_ring_count = count;
    g_ring_idx = count - 1;

    int active_src = g_ring_fds[g_ring_idx];
    int64_t initial_size = fd_size(active_src);

    int cur = g_log_fd.load(std::memory_order_acquire);
    bool switched = false;
    if (cur >= 0) {
        switched = replace_fd_cloexec(active_src, cur);
    } else {
        int slot = dup_above_stdio(active_src);
        if (slot >= 0) {
            g_log_fd.store(slot, std::memory_order_release);
            switched = true;
        }
    }

    if (!switched) {
        close_ring_fds_locked();
        g_rotating.store(false, std::memory_order_release);
        return false;
    }

    g_max_segment_bytes.store(max_segment_bytes, std::memory_order_relaxed);
    g_min_prio.store(min_priority, std::memory_order_relaxed);
    g_tz_offset_sec.store(tz_offset_sec, std::memory_order_relaxed);
    g_written.store(initial_size, std::memory_order_relaxed);
    g_mode.store(MODE_RING, std::memory_order_release);
    g_rotating.store(false, std::memory_order_release);

    if (install_hook) {
        install_liblog_hook_locked();
    }
    sync_liblog_min_priority_locked(min_priority);
    return true;
}

void SetMinPriority(int32_t priority) {
    MutexGuard lock(g_config_mu);
    g_min_prio.store(priority, std::memory_order_relaxed);
    sync_liblog_min_priority_locked(priority);
}

void SetTzOffsetSeconds(int32_t offset_sec) {
    g_tz_offset_sec.store(offset_sec, std::memory_order_relaxed);
}

bool IsLiblogHooked() {
    return g_hooked.load(std::memory_order_acquire);
}

void WriteEntry(int32_t buffer_id, int32_t priority,
                const char *tag, size_t tag_len,
                const char *msg, size_t msg_len) {
    int saved_errno = errno;
    if (priority >= g_min_prio.load(std::memory_order_relaxed)) {
        write_formatted(buffer_id, priority, tag, tag_len, msg, msg_len);
    }
    errno = saved_errno;
}

void WriteRaw(const char *text, size_t len) {
    if (!text || len == 0) return;
    int saved_errno = errno;
    int fd = g_log_fd.load(std::memory_order_acquire);
    if (fd >= 0) {
        int64_t limit = g_max_segment_bytes.load(std::memory_order_relaxed);
        if (g_mode.load(std::memory_order_acquire) == MODE_STDERR &&
            limit > 0 && g_written.load(std::memory_order_relaxed) >= limit) {
            errno = saved_errno;
            return;
        }
        ssize_t n;
        do {
            n = write(fd, text, len);
        } while (n < 0 && errno == EINTR);
        if (n > 0) {
            int64_t total = g_written.fetch_add(n, std::memory_order_relaxed) + n;
            if (limit > 0 && total >= limit) {
                maybe_rotate();
            }
        }
    }
    errno = saved_errno;
}

bool ClearPathFiles() {
    MutexGuard lock(g_config_mu);
    if (g_mode.load(std::memory_order_acquire) != MODE_PATH) return false;

    acquire_rotation_barrier();
    char path[512];
    for (int i = 0; i < g_max_files; ++i) {
        build_segment_path(path, sizeof(path), i);
        unlink(path);
    }
    build_segment_path(path, sizeof(path), 0);
    int fresh = open(path, O_WRONLY | O_CREAT | O_TRUNC | O_APPEND | O_CLOEXEC, 0644);
    bool ok = false;
    if (fresh >= 0) {
        int cur = g_log_fd.load(std::memory_order_acquire);
        if (cur >= 0) {
            ok = replace_fd_cloexec(fresh, cur);
            close(fresh);
        } else {
            int slot = dup_above_stdio(fresh);
            close(fresh);
            if (slot >= 0) {
                g_log_fd.store(slot, std::memory_order_release);
                ok = true;
            }
        }
        if (ok) {
            g_written.store(0, std::memory_order_relaxed);
        }
    }
    g_rotating.store(false, std::memory_order_release);
    return ok;
}

}  // namespace meowlog

extern "C" {

JNIEXPORT jboolean JNICALL
Java_com_aliothmoon_maameow_utils_log_NativeLogLib_nativeInitPath(
    JNIEnv *env, jclass,
    jstring jDir, jstring jBase, jstring jExt,
    jlong maxSegmentBytes, jint maxFiles,
    jint minPriority, jint tzOffsetSec, jboolean installHook) {
    if (!jDir || !jBase || !jExt) return JNI_FALSE;
    const char *dir = env->GetStringUTFChars(jDir, nullptr);
    const char *base = env->GetStringUTFChars(jBase, nullptr);
    const char *ext = env->GetStringUTFChars(jExt, nullptr);
    bool ok = meowlog::InitPath(dir, base, ext,
                                static_cast<int64_t>(maxSegmentBytes),
                                static_cast<int>(maxFiles),
                                static_cast<int32_t>(minPriority),
                                static_cast<int32_t>(tzOffsetSec),
                                installHook == JNI_TRUE);
    env->ReleaseStringUTFChars(jDir, dir);
    env->ReleaseStringUTFChars(jBase, base);
    env->ReleaseStringUTFChars(jExt, ext);
    return ok ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT jboolean JNICALL
Java_com_aliothmoon_maameow_utils_log_NativeLogLib_nativeInitFromStderr(
    JNIEnv *, jclass,
    jint minPriority, jint tzOffsetSec, jboolean installHook) {
    return meowlog::InitFromStderr(static_cast<int32_t>(minPriority),
                                   static_cast<int32_t>(tzOffsetSec),
                                   installHook == JNI_TRUE)
               ? JNI_TRUE
               : JNI_FALSE;
}

JNIEXPORT jboolean JNICALL
Java_com_aliothmoon_maameow_utils_log_NativeLogLib_nativeAttachFdRing(
    JNIEnv *env, jclass,
    jintArray jFds, jlong maxSegmentBytes,
    jint minPriority, jint tzOffsetSec, jboolean installHook) {
    if (!jFds) return JNI_FALSE;
    jsize count = env->GetArrayLength(jFds);
    if (count <= 0) return JNI_FALSE;
    jint *raw = env->GetIntArrayElements(jFds, nullptr);
    if (!raw) return JNI_FALSE;
    bool ok = meowlog::AttachFdRing(raw, static_cast<int>(count),
                                    static_cast<int64_t>(maxSegmentBytes),
                                    static_cast<int32_t>(minPriority),
                                    static_cast<int32_t>(tzOffsetSec),
                                    installHook == JNI_TRUE);
    env->ReleaseIntArrayElements(jFds, raw, JNI_ABORT);
    return ok ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT void JNICALL
Java_com_aliothmoon_maameow_utils_log_NativeLogLib_nativeSetMinPriority(
    JNIEnv *, jclass, jint priority) {
    meowlog::SetMinPriority(static_cast<int32_t>(priority));
}

JNIEXPORT void JNICALL
Java_com_aliothmoon_maameow_utils_log_NativeLogLib_nativeSetTzOffsetSeconds(
    JNIEnv *, jclass, jint offsetSec) {
    meowlog::SetTzOffsetSeconds(static_cast<int32_t>(offsetSec));
}

JNIEXPORT jboolean JNICALL
Java_com_aliothmoon_maameow_utils_log_NativeLogLib_nativeIsLiblogHooked(
    JNIEnv *, jclass) {
    return meowlog::IsLiblogHooked() ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT void JNICALL
Java_com_aliothmoon_maameow_utils_log_NativeLogLib_nativeWriteEntryBytes(
    JNIEnv *env, jclass,
    jint bufferId, jint priority, jbyteArray jTagUtf8, jbyteArray jMsgUtf8) {
    jsize tagLen = jTagUtf8 ? env->GetArrayLength(jTagUtf8) : 0;
    jsize msgLen = jMsgUtf8 ? env->GetArrayLength(jMsgUtf8) : 0;
    jbyte *tag = (jTagUtf8 && tagLen > 0) ? env->GetByteArrayElements(jTagUtf8, nullptr) : nullptr;
    jbyte *msg = (jMsgUtf8 && msgLen > 0) ? env->GetByteArrayElements(jMsgUtf8, nullptr) : nullptr;
    meowlog::WriteEntry(static_cast<int32_t>(bufferId),
                        static_cast<int32_t>(priority),
                        reinterpret_cast<const char *>(tag),
                        tag ? static_cast<size_t>(tagLen) : 0,
                        reinterpret_cast<const char *>(msg),
                        msg ? static_cast<size_t>(msgLen) : 0);
    if (tag) env->ReleaseByteArrayElements(jTagUtf8, tag, JNI_ABORT);
    if (msg) env->ReleaseByteArrayElements(jMsgUtf8, msg, JNI_ABORT);
}

JNIEXPORT void JNICALL
Java_com_aliothmoon_maameow_utils_log_NativeLogLib_nativeWriteRawBytes(
    JNIEnv *env, jclass, jbyteArray jTextUtf8) {
    if (!jTextUtf8) return;
    jsize len = env->GetArrayLength(jTextUtf8);
    if (len <= 0) return;
    jbyte *text = env->GetByteArrayElements(jTextUtf8, nullptr);
    if (text) {
        meowlog::WriteRaw(reinterpret_cast<const char *>(text), static_cast<size_t>(len));
        env->ReleaseByteArrayElements(jTextUtf8, text, JNI_ABORT);
    }
}

JNIEXPORT jboolean JNICALL
Java_com_aliothmoon_maameow_utils_log_NativeLogLib_nativeClearPathFiles(
    JNIEnv *, jclass) {
    return meowlog::ClearPathFiles() ? JNI_TRUE : JNI_FALSE;
}

}  // extern "C"
