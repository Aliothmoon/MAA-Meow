package com.aliothmoon.maameow.bridge;

import android.graphics.Bitmap;
import android.os.ParcelFileDescriptor;
import android.view.Surface;

import com.aliothmoon.maameow.third.Ln;

import dalvik.annotation.optimization.FastNative;

public class NativeBridgeLib {
    public static boolean LOADED;

    public interface ShmListener {
        int[] allocateShmPair(long pixelsBytes, int ctrlBytes);

        void onShmChanged(
                ParcelFileDescriptor pixelsFd,
                ParcelFileDescriptor ctrlFd
        );

        void onShmDetached(int epoch);
    }

    private static volatile ShmListener shmListener;

    static {
        try {
            System.loadLibrary("bridge");
            LOADED = true;
        } catch (Throwable e) {
            LOADED = false;
            Ln.e("NativeBridgeLib static initializer: ", e);
        }
    }

    public static void setShmListener(ShmListener listener) {
        shmListener = listener;
    }

    // 优先请求 :maacore 侧分配 appdomain_tmpfs，未附着或失败时返回 null 回退本地分配
    @SuppressWarnings("unused")
    private static int[] allocateShmFromClient(long pixelsBytes, int ctrlBytes) {
        ShmListener listener = shmListener;
        if (listener == null) return null;
        try {
            return listener.allocateShmPair(pixelsBytes, ctrlBytes);
        } catch (Throwable t) {
            Ln.w("NativeBridgeLib.allocateShmFromClient failed: " + t.getMessage());
            return null;
        }
    }

    // 由 native InitFrameBuffers 回调，接管 dup 出的 fd 生命周期
    @SuppressWarnings("unused")
    private static void onShmChanged(int rawPixelsFd, int rawCtrlFd) {
        ParcelFileDescriptor pixelsFd = ParcelFileDescriptor.adoptFd(rawPixelsFd);
        ParcelFileDescriptor ctrlFd = ParcelFileDescriptor.adoptFd(rawCtrlFd);
        ShmListener listener = shmListener;
        if (listener == null) {
            closeQuietly(pixelsFd);
            closeQuietly(ctrlFd);
            return;
        }
        try {
            listener.onShmChanged(pixelsFd, ctrlFd);
        } catch (Throwable t) {
            Ln.w("NativeBridgeLib.onShmChanged listener failed: " + t.getMessage());
        } finally {
            closeQuietly(pixelsFd);
            closeQuietly(ctrlFd);
        }
    }

    @SuppressWarnings("unused")
    private static void onShmDetached(int epoch) {
        ShmListener listener = shmListener;
        if (listener != null) {
            try {
                listener.onShmDetached(epoch);
            } catch (Throwable t) {
                Ln.w("NativeBridgeLib.onShmDetached listener failed: " + t.getMessage());
            }
        }
    }

    private static void closeQuietly(ParcelFileDescriptor pfd) {
        if (pfd == null) return;
        try {
            pfd.close();
        } catch (Throwable ignored) {
        }
    }

    @FastNative
    public static native String ping();

    public static native Surface setupNativeCapturer(int width, int height);

    public static native void releaseNativeCapturer();

    public static native void setPreviewSurface(Object surface);

    public static native void setPreviewMinIntervalMs(int intervalMs);

    /** 停掉预览渲染线程并断开 Surface，阻塞到线程退出 */
    public static native void shutdownPreview();

    public static native Bitmap getFrameBufferBitmap();

    @FastNative
    public static native long getFrameCount();

    public static native boolean blankFrame(long expectedFrameCount);

    /** 采集收尾停在哪一步，没在收尾返回空串 */
    public static native String describeReleaseStage();

    /** :maacore 死亡或断链时立刻释放其可能占着的槽位 */
    public static native void clearRemotePinnedSlot();

    /** 若已有活跃 SHM，通过统一 onShmChanged 回调向当前监听器重推一次 */
    public static native void pushCurrentShm();

    /** 若当前 SHM 为本地回退分配，经已附着客户端重分配为 appdomain_tmpfs 并推送 */
    public static native boolean ensureClientAllocatedShm();

    /** 若有未落盘的新帧则现场转成 BGR 写入 SHM */
    public static native boolean ensureLatestFrame();
}
