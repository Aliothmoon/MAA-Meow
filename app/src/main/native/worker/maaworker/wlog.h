#ifndef MAAMEOW_WORKER_WLOG_H
#define MAAMEOW_WORKER_WLOG_H

#include "meowlog.h"
#include <android/log.h>
#include <cstdarg>
#include <cstdio>

#define WLOG_TAG "MaaWorker"

namespace maameow {

__attribute__((format(printf, 2, 3)))
inline void WlogPrint(int prio, const char *fmt, ...) {
    va_list ap;
    va_start(ap, fmt);
    if (meowlog::IsLiblogHooked()) {
        __android_log_vprint(prio, WLOG_TAG, fmt, ap);
        va_end(ap);
        return;
    }
    char buf[4200];
    int n = std::vsnprintf(buf, sizeof(buf), fmt, ap);
    va_end(ap);
    if (n < 0) return;
    size_t len = static_cast<size_t>(n);
    if (len >= sizeof(buf)) len = sizeof(buf) - 1;
    __android_log_write(prio, WLOG_TAG, buf);
    meowlog::WriteEntry(LOG_ID_MAIN, prio, WLOG_TAG, sizeof(WLOG_TAG) - 1, buf, len);
}

}  // namespace maameow

#define WLOGI(...) ::maameow::WlogPrint(ANDROID_LOG_INFO, __VA_ARGS__)
#define WLOGW(...) ::maameow::WlogPrint(ANDROID_LOG_WARN, __VA_ARGS__)
#define WLOGE(...) ::maameow::WlogPrint(ANDROID_LOG_ERROR, __VA_ARGS__)

#endif // MAAMEOW_WORKER_WLOG_H
