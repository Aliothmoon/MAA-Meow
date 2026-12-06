package com.aliothmoon.maameow.vfs;

import androidx.annotation.Nullable;

/**
 * libmaapak.so 的 JNI 桥接：App 进程读内置 pak 与资源更新包，不带 hook 库
 * worker 内的同一套读引擎静态链进 libmaaworker
 */
public final class NativeVfsLib {

    private static volatile boolean loaded = false;

    static {
        try {
            System.loadLibrary("maapak");
            loaded = true;
        } catch (Throwable ignored) {
            loaded = false;
        }
    }

    private NativeVfsLib() {
    }

    public static boolean isLoaded() {
        return loaded;
    }

    public static native long packOpenFd(int fd, long offset, long size);

    public static native long packOpenFile(byte[] pathUtf8);

    public static native void packClose(long handle);

    @Nullable
    public static native byte[] packVersion(long handle);

    @Nullable
    public static native byte[] packOverlayRead(long baseHandle, long overlayHandle, byte[] relPathUtf8);

    @Nullable
    public static native byte[] packOverlayList(long baseHandle, long overlayHandle, byte[] relDirUtf8);

    @Nullable
    public static native byte[] packExportMeta(long handle);

    @Nullable
    public static native byte[] packWhiteouts(long handle);
}
