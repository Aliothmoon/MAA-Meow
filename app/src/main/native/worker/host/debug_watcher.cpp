#include "debug_watcher.h"

#include <android/log.h>
#include <atomic>
#include <cerrno>
#include <climits>
#include <dirent.h>
#include <poll.h>
#include <sys/inotify.h>
#include <sys/stat.h>
#include <thread>
#include <unistd.h>
#include <unordered_map>

#define TAG "DebugWatcher"

namespace maameow::whost {

namespace {

constexpr uint32_t kMask = IN_CREATE | IN_CLOSE_WRITE | IN_DELETE | IN_MOVED_FROM | IN_MOVED_TO | IN_DELETE_SELF;
constexpr int kCoalesceMs = 500;

std::atomic<bool> g_started{false};

void MkdirAll(const std::string &path) {
    std::string cur;
    for (size_t pos = 1; pos != std::string::npos;) {
        pos = path.find('/', pos + 1);
        cur = path.substr(0, pos);
        mkdir(cur.c_str(), 0700);
    }
}

void AddTree(int fd, const std::string &dir, std::unordered_map<int, std::string> &watches) {
    const int wd = inotify_add_watch(fd, dir.c_str(), kMask | IN_ONLYDIR);
    if (wd < 0) return;
    watches[wd] = dir;
    DIR *d = opendir(dir.c_str());
    if (!d) return;
    while (dirent *e = readdir(d)) {
        if (e->d_type != DT_DIR || e->d_name[0] == '.') continue;
        AddTree(fd, dir + "/" + e->d_name, watches);
    }
    closedir(d);
}

void Run(std::string root, std::function<void()> on_change) {
    const int fd = inotify_init1(IN_CLOEXEC | IN_NONBLOCK);
    if (fd < 0) {
        __android_log_print(ANDROID_LOG_ERROR, TAG, "inotify_init1 errno=%d", errno);
        return;
    }
    MkdirAll(root);
    std::unordered_map<int, std::string> watches;
    AddTree(fd, root, watches);

    alignas(inotify_event) char buf[16 * 1024];
    bool dirty = false;
    for (;;) {
        pollfd p{fd, POLLIN, 0};
        const int rc = poll(&p, 1, dirty ? kCoalesceMs : -1);
        if (rc < 0) {
            if (errno == EINTR) continue;
            break;
        }
        if (rc == 0) {
            // 安静了 0.5 秒才提示，截图连拍时合并成一次
            dirty = false;
            on_change();
            continue;
        }
        for (;;) {
            const ssize_t n = read(fd, buf, sizeof(buf));
            if (n <= 0) break;
            for (char *ptr = buf; ptr < buf + n;) {
                auto *ev = reinterpret_cast<inotify_event *>(ptr);
                ptr += sizeof(inotify_event) + ev->len;
                dirty = true;
                if (ev->mask & IN_Q_OVERFLOW) continue;
                if (ev->mask & IN_IGNORED) {
                    watches.erase(ev->wd);
                    continue;
                }
                if ((ev->mask & (IN_CREATE | IN_MOVED_TO)) && (ev->mask & IN_ISDIR) && ev->len > 0) {
                    auto it = watches.find(ev->wd);
                    if (it != watches.end()) AddTree(fd, it->second + "/" + ev->name, watches);
                }
                // 根目录被整个删掉（如清理运行目录）后重建并重新监听
                if ((ev->mask & IN_DELETE_SELF) && watches.count(ev->wd) && watches[ev->wd] == root) {
                    MkdirAll(root);
                    AddTree(fd, root, watches);
                }
            }
        }
    }
    close(fd);
}

} // namespace

bool StartDebugWatcher(const std::string &root, std::function<void()> on_change) {
    bool expected = false;
    if (!g_started.compare_exchange_strong(expected, true)) return true;
    std::thread(Run, root, std::move(on_change)).detach();
    return true;
}

} // namespace maameow::whost
