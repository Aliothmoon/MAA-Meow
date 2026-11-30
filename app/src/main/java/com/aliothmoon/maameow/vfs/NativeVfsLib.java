package com.aliothmoon.maameow.vfs;

import android.util.Log;
import com.aliothmoon.maameow.utils.log.NativeLogLib;

import androidx.annotation.Nullable;

import com.bytedance.android.bytehook.ByteHook;

/**
 * libmaavfs.so 的 JNI 桥接：
 * - :maacore 进程通过 init 挂载 Overlay VFS 并安装 ByteHook libc 拦截
 * - App 进程复用同一套 C++ PackArchive / PackOverlay 读引擎（不安装 ByteHook）
 */
public final class NativeVfsLib {

    private static final String TAG = "NativeVfsLib";
    private static volatile boolean loaded = false;

    static {
        try {
            System.loadLibrary("maavfs");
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

    public static boolean init(
            int baseApkFd,
            long basePackOffset,
            long basePackSize,
            @Nullable String overlayPackPath
    ) {
        if (!loaded) {
            return false;
        }
        // ByteHook 1.1.x 在 arm64 上依赖 ShadowHook 监听 dl_init，必须先走 Java 入口完成联调初始化
        int bhRc = ByteHook.init();
        if (bhRc != 0) {
            String msg = "ByteHook.init failed: rc=" + bhRc;
            Log.e(TAG, msg);
            if (!NativeLogLib.isLiblogHooked()) {
                NativeLogLib.writeEntry(NativeLogLib.LOG_ID_MAIN, Log.ERROR, TAG, msg);
            }
            return false;
        }
        return nativeInit(baseApkFd, basePackOffset, basePackSize, overlayPackPath);
    }

    private static native boolean nativeInit(
            int baseApkFd,
            long basePackOffset,
            long basePackSize,
            @Nullable String overlayPackPath
    );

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
