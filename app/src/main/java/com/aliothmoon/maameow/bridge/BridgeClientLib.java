package com.aliothmoon.maameow.bridge;

import android.os.ParcelFileDescriptor;

/**
 * :maacore 进程侧的 libbridge_client.so JNI 桥接
 *
 * 映射特权进程传来的 3 槽只读像素区 + 4KB 控制页，提供零拷贝 GetLockedPixels/UnlockPixels
 */
public final class BridgeClientLib {

    public static volatile boolean LOADED = false;

    static {
        try {
            System.loadLibrary("bridge_client");
            LOADED = true;
        } catch (Throwable ignored) {
            LOADED = false;
        }
    }

    private BridgeClientLib() {
    }

    public static ParcelFileDescriptor[] createShmPair(long pixelsBytes, int ctrlBytes) {
        if (!LOADED || pixelsBytes <= 0 || ctrlBytes <= 0) return null;
        int[] fds = nativeCreateShmPair(pixelsBytes, ctrlBytes);
        if (fds == null || fds.length != 2 || fds[0] < 0 || fds[1] < 0) return null;
        return new ParcelFileDescriptor[]{
                ParcelFileDescriptor.adoptFd(fds[0]),
                ParcelFileDescriptor.adoptFd(fds[1]),
        };
    }

    public static boolean attachShm(
            ParcelFileDescriptor pixelsFd,
            ParcelFileDescriptor ctrlFd
    ) {
        if (!LOADED || pixelsFd == null || ctrlFd == null) return false;
        // 传入 fd 后原生层立即 dup 接管，Java 侧照常关闭 ParcelFileDescriptor
        return nativeAttachShm(pixelsFd.getFd(), ctrlFd.getFd());
    }

    public static void detachShm(int epoch) {
        if (!LOADED) return;
        nativeDetachShm(epoch);
    }

    private static native int[] nativeCreateShmPair(long pixelsBytes, int ctrlBytes);

    private static native boolean nativeAttachShm(int pixelsFd, int ctrlFd);

    private static native void nativeDetachShm(int epoch);
}
