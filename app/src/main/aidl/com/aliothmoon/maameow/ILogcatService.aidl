package com.aliothmoon.maameow;

import android.os.ParcelFileDescriptor;

interface ILogcatService {
    oneway void destroy() = 16777114;
    // App 传匿名管道写端，特权进程只负责往管道写过滤后的 logcat 行，不碰存储目录
    void startCaptureToPipe(int pid, in ParcelFileDescriptor fd) = 2;
}
