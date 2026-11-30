package com.aliothmoon.maameow;

import android.os.ParcelFileDescriptor;

interface IBridgeShmCallback {
    /** 由 :maacore (untrusted_app) 创建共享内存，带 appdomain_tmpfs 标签，避开 Root/ROM 下的 SELinux 拒绝 */
    ParcelFileDescriptor[] allocateShmPair(long pixelsBytes, int ctrlBytes);

    oneway void onShmAttached(
        in ParcelFileDescriptor pixelsFd,
        in ParcelFileDescriptor ctrlFd
    );

    oneway void onShmDetached(int epoch);
}
