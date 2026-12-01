package com.aliothmoon.maameow.root;

import android.os.Process;
import android.util.Log;

import com.aliothmoon.maameow.third.Ln;
import com.aliothmoon.maameow.utils.log.NativeLogLib;

/** 经反射在业务 ClassLoader 内初始化原生日志 */
public final class RemoteLogBootstrap {

    private RemoteLogBootstrap() {
    }

    /** 返回 liblog 钩子是否激活 */
    public static boolean initEarlyStderr(String nativeLibDir) {
        boolean loaded = NativeLogLib.ensureLoaded() || NativeLogLib.loadFromDir(nativeLibDir);
        if (!loaded) {
            return false;
        }
        if (NativeLogLib.initFromStderr(Log.VERBOSE)) {
            Ln.setNativeLogActive(true);
            return NativeLogLib.isLiblogHooked();
        }
        return false;
    }

    public static boolean attachFdRing(
            int[] rawFds,
            long maxSegmentBytes,
            int minPriority,
            int tzOffsetSec
    ) {
        if (!NativeLogLib.attachFdRing(rawFds, maxSegmentBytes, minPriority, tzOffsetSec)) {
            return false;
        }
        Ln.setNativeLogActive(true);
        NativeLogLib.writeRaw("\n=== RemoteService Start pid=" + Process.myPid() + " ===\n");
        return true;
    }

    public static void clampMinPriorityWarn() {
        NativeLogLib.setMinPriority(Log.WARN);
    }

    public static boolean isLiblogHooked() {
        return NativeLogLib.isLiblogHooked();
    }
}
