package com.aliothmoon.maameow.utils.log;

import android.annotation.SuppressLint;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.util.TimeZone;

public final class NativeLogLib {

    public static final int LOG_ID_MAIN = 0;

    private static volatile boolean loaded = false;
    private static volatile boolean initialized = false;
    private static volatile boolean hooked = false;

    private NativeLogLib() {
    }

    public static boolean ensureLoaded() {
        if (loaded) return true;
        synchronized (NativeLogLib.class) {
            if (loaded) return true;
            try {
                System.loadLibrary("meowlog");
                loaded = true;
            } catch (Throwable tr) {
                System.err.println("[NativeLogLib] loadLibrary(meowlog) failed: " + tr);
                loaded = false;
            }
            return loaded;
        }
    }

    @SuppressLint("UnsafeDynamicallyLoadedCode")
    public static boolean loadFromDir(String nativeLibDir) {
        if (loaded) return true;
        if (nativeLibDir == null || nativeLibDir.isEmpty()) return ensureLoaded();
        synchronized (NativeLogLib.class) {
            if (loaded) return true;
            try {
                File so = new File(nativeLibDir, "libmeowlog.so");
                if (so.isFile()) {
                    System.load(so.getAbsolutePath());
                    loaded = true;
                    return true;
                }
            } catch (Throwable tr) {
                System.err.println("[NativeLogLib] load(" + nativeLibDir + "/libmeowlog.so) failed: " + tr);
            }
            return ensureLoaded();
        }
    }

    public static boolean isLoaded() {
        return loaded;
    }

    public static boolean isInitialized() {
        return initialized;
    }

    public static boolean isLiblogHooked() {
        return hooked;
    }

    public static int currentTzOffsetSeconds() {
        return TimeZone.getDefault().getOffset(System.currentTimeMillis()) / 1000;
    }

    public static boolean initPath(
            String dir,
            String baseName,
            String ext,
            long maxSegmentBytes,
            int maxFiles,
            int minPriority
    ) {
        if (!ensureLoaded()) return false;
        boolean ok = nativeInitPath(
                dir,
                baseName,
                ext,
                maxSegmentBytes,
                maxFiles,
                minPriority,
                currentTzOffsetSeconds(),
                true
        );
        if (ok) {
            initialized = true;
            hooked = nativeIsLiblogHooked();
        }
        return ok;
    }

    public static boolean initFromStderr(int minPriority) {
        if (!ensureLoaded()) return false;
        boolean ok = nativeInitFromStderr(minPriority, currentTzOffsetSeconds(), true);
        if (ok) {
            initialized = true;
            hooked = nativeIsLiblogHooked();
        }
        return ok;
    }

    public static boolean attachFdRing(
            int[] fds,
            long maxSegmentBytes,
            int minPriority,
            int tzOffsetSec
    ) {
        if (!ensureLoaded() || fds == null || fds.length == 0) return false;
        boolean ok = nativeAttachFdRing(fds, maxSegmentBytes, minPriority, tzOffsetSec, true);
        if (ok) {
            initialized = true;
            hooked = nativeIsLiblogHooked();
        }
        return ok;
    }

    public static void setMinPriority(int priority) {
        if (!loaded) return;
        nativeSetMinPriority(priority);
    }

    public static void setTzOffsetSeconds(int offsetSec) {
        if (!loaded) return;
        nativeSetTzOffsetSeconds(offsetSec);
    }

    public static void writeEntry(int bufferId, int priority, String tag, String message) {
        if (!initialized) return;
        byte[] tagBytes = tag != null ? tag.getBytes(StandardCharsets.UTF_8) : null;
        byte[] msgBytes = message != null ? message.getBytes(StandardCharsets.UTF_8) : null;
        nativeWriteEntryBytes(bufferId, priority, tagBytes, msgBytes);
    }

    public static void writeRaw(String text) {
        if (!initialized || text == null || text.isEmpty()) return;
        nativeWriteRawBytes(text.getBytes(StandardCharsets.UTF_8));
    }

    public static boolean clearPathFiles() {
        if (!initialized) return false;
        return nativeClearPathFiles();
    }

    private static native boolean nativeInitPath(
            String dir,
            String baseName,
            String ext,
            long maxSegmentBytes,
            int maxFiles,
            int minPriority,
            int tzOffsetSec,
            boolean installHook
    );

    private static native boolean nativeInitFromStderr(
            int minPriority,
            int tzOffsetSec,
            boolean installHook
    );

    private static native boolean nativeAttachFdRing(
            int[] fds,
            long maxSegmentBytes,
            int minPriority,
            int tzOffsetSec,
            boolean installHook
    );

    private static native void nativeSetMinPriority(int priority);

    private static native void nativeSetTzOffsetSeconds(int offsetSec);

    private static native boolean nativeIsLiblogHooked();

    private static native void nativeWriteEntryBytes(int bufferId, int priority, byte[] tagUtf8, byte[] msgUtf8);

    private static native void nativeWriteRawBytes(byte[] textUtf8);

    private static native boolean nativeClearPathFiles();
}
