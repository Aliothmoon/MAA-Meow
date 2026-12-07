package com.aliothmoon.maameow.bridge;

import androidx.annotation.Nullable;

import com.aliothmoon.maameow.third.Ln;

/**
 * libbridge 内 worker 宿主的 JNI 桥接（特权进程）
 * 调用 payload 按 worker_proto.h 编码；native 线程经静态方法上行
 */
public final class WorkerHostLib {

    public interface Listener {
        void onEvent(int msg, byte[] jsonUtf8);

        boolean onTouch(int action, int x, int y, int contact, int displayId);

        boolean onKey(int action, int keyCode, int displayId);

        boolean onStartApp(String packageName, int displayId, boolean forceStop);

        void onWorkerExit(int pid, boolean signaled, int value, int reason, byte[] stderrUtf8);

        void onDebugChanged();
    }

    private static volatile Listener listener;

    private WorkerHostLib() {
    }

    public static void setListener(@Nullable Listener l) {
        listener = l;
    }

    /** 拉起 nativeLibraryDir 下的 worker 并等到就绪，返回 pid；已在运行或失败返回 -1 */
    public static native int start();

    @Nullable
    public static native byte[] lastStartFailure();

    /** 返回 [status(i32 LE)][payload]；timeoutMs <= 0 不限时 */
    public static native byte[] call(int type, byte[] payload, @Nullable int[] fds, int timeoutMs);

    public static native void post(int type, byte[] payload);

    public static native void shutdown(int graceMs);

    public static native void kill();

    public static native int pid();

    /** 递归监听 worker 本地 debug 目录，变化合并后经 onDebugChanged 上行；只启动一次 */
    public static native void startDebugWatch(String root);

    @SuppressWarnings("unused")
    private static void onEvent(int msg, byte[] jsonUtf8) {
        Listener l = listener;
        if (l == null) return;
        try {
            l.onEvent(msg, jsonUtf8);
        } catch (Throwable t) {
            Ln.w("WorkerHostLib.onEvent failed: " + t.getMessage());
        }
    }

    @SuppressWarnings("unused")
    private static boolean onTouch(int action, int x, int y, int contact, int displayId) {
        Listener l = listener;
        try {
            return l != null && l.onTouch(action, x, y, contact, displayId);
        } catch (Throwable t) {
            Ln.w("WorkerHostLib.onTouch failed: " + t.getMessage());
            return false;
        }
    }

    @SuppressWarnings("unused")
    private static boolean onKey(int action, int keyCode, int displayId) {
        Listener l = listener;
        try {
            return l != null && l.onKey(action, keyCode, displayId);
        } catch (Throwable t) {
            Ln.w("WorkerHostLib.onKey failed: " + t.getMessage());
            return false;
        }
    }

    @SuppressWarnings("unused")
    private static boolean onStartApp(String packageName, int displayId, boolean forceStop) {
        Listener l = listener;
        try {
            return l != null && l.onStartApp(packageName, displayId, forceStop);
        } catch (Throwable t) {
            Ln.w("WorkerHostLib.onStartApp failed: " + t.getMessage());
            return false;
        }
    }

    @SuppressWarnings("unused")
    private static void onDebugChanged() {
        Listener l = listener;
        if (l == null) return;
        try {
            l.onDebugChanged();
        } catch (Throwable t) {
            Ln.w("WorkerHostLib.onDebugChanged failed: " + t.getMessage());
        }
    }

    @SuppressWarnings("unused")
    private static void onWorkerExit(int pid, boolean signaled, int value, int reason, byte[] stderrUtf8) {
        Listener l = listener;
        if (l == null) return;
        try {
            l.onWorkerExit(pid, signaled, value, reason, stderrUtf8);
        } catch (Throwable t) {
            Ln.w("WorkerHostLib.onWorkerExit failed: " + t.getMessage());
        }
    }
}
