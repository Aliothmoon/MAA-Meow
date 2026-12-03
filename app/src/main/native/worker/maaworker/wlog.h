#ifndef MAAMEOW_WORKER_WLOG_H
#define MAAMEOW_WORKER_WLOG_H

#include <android/log.h>

#define WLOG_TAG "MaaWorker"
#define WLOGI(...) __android_log_print(ANDROID_LOG_INFO, WLOG_TAG, __VA_ARGS__)
#define WLOGW(...) __android_log_print(ANDROID_LOG_WARN, WLOG_TAG, __VA_ARGS__)
#define WLOGE(...) __android_log_print(ANDROID_LOG_ERROR, WLOG_TAG, __VA_ARGS__)

#endif // MAAMEOW_WORKER_WLOG_H
