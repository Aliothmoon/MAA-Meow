package com.aliothmoon.maameow.third.wrappers;

import android.os.Build;
import android.os.IBinder;
import android.os.IInterface;
import android.os.SystemClock;
import android.os.WorkSource;
import android.view.Display;

import com.aliothmoon.maameow.constant.AndroidVersions;
import com.aliothmoon.maameow.third.FakeContext;
import com.aliothmoon.maameow.third.Ln;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;

public final class PowerManager {
    private static final int USER_ACTIVITY_EVENT_OTHER = 0;
    private static final int WAKE_REASON_APPLICATION = 2;
    private static final int GO_TO_SLEEP_REASON_APPLICATION = 2;
    private static final String DEFAULT_WAKE_DETAILS = "maameow:wake";
    private static final String SHUTDOWN_REASON_USER_REQUESTED = "userrequested";
    private final IInterface manager;
    private Method isScreenOnMethod;
    private Method userActivityMethod;
    private Method wakeUpMethod;
    private int wakeUpMethodVersion = -1;
    private Method wakeUpWithDisplayIdMethod;
    private Method goToSleepMethod;
    private int goToSleepMethodVersion = -1;
    private Method shutdownMethod;
    private Method acquireWakeLockMethod;
    private Method releaseWakeLockMethod;

    // ───────────────── wakeUp ─────────────────
    // 比注入 KEYCODE_WAKEUP 可靠：不经过 PhoneWindowManager 的按键策略

    PowerManager(IInterface manager) {
        this.manager = manager;
    }

    static PowerManager create() {
        IInterface manager = ServiceManager.getService("power", "android.os.IPowerManager");
        return new PowerManager(manager);
    }

    /**
     * Binder 已发出后读回包时 AppOps 会走 DeviceConfig → Settings → ContentResolver
     * FakeContext 的 acquireProvider 若被 R8 删掉会 AbstractMethodError，不代表系统没执行
     */
    static boolean isClientSideProviderError(Throwable cause) {
        for (Throwable t = cause; t != null; t = t.getCause()) {
            if (t instanceof AbstractMethodError) {
                return true;
            }
        }
        return false;
    }

    private static boolean handlePowerInvokeError(String name, InvocationTargetException e) {
        if (isClientSideProviderError(e.getCause())) {
            Ln.w(name + "() likely applied; client ContentResolver/AppOps failed: " + e.getCause());
            return true;
        }
        Ln.e("Could not invoke " + name, e);
        return false;
    }

    private Method getIsScreenOnMethod() throws NoSuchMethodException {
        if (isScreenOnMethod == null) {
            if (Build.VERSION.SDK_INT >= AndroidVersions.API_34_ANDROID_14) {
                isScreenOnMethod = manager.getClass().getMethod("isDisplayInteractive", int.class);
            } else {
                isScreenOnMethod = manager.getClass().getMethod("isInteractive");
            }
        }
        return isScreenOnMethod;
    }

    public boolean isScreenOn(int displayId) {
        return Boolean.TRUE.equals(isScreenOnOrNull(displayId));
    }

    /** 反射失败返回 null，与灭屏区分开 */
    public Boolean isScreenOnOrNull(int displayId) {
        try {
            Method method = getIsScreenOnMethod();
            if (Build.VERSION.SDK_INT >= AndroidVersions.API_34_ANDROID_14) {
                return (boolean) method.invoke(manager, displayId);
            }
            return (boolean) method.invoke(manager);
        } catch (ReflectiveOperationException e) {
            Ln.e("Could not invoke method", e);
            return null;
        }
    }

    // ───────────────── goToSleep ─────────────────

    private Method getUserActivityMethod() throws NoSuchMethodException {
        if (userActivityMethod == null) {
            if (Build.VERSION.SDK_INT >= AndroidVersions.API_31_ANDROID_12) {
                // userActivity(int displayId, long time, int event, int flags);
                userActivityMethod = manager.getClass().getMethod("userActivity", int.class, long.class, int.class, int.class);
            } else {
                // userActivity(long time, int event, int flags);
                userActivityMethod = manager.getClass().getMethod("userActivity", long.class, int.class, int.class);
            }
        }
        return userActivityMethod;
    }

    public void userActivity(int displayId) {
        try {
            Method method = getUserActivityMethod();
            long time = SystemClock.uptimeMillis();
            if (Build.VERSION.SDK_INT >= AndroidVersions.API_31_ANDROID_12) {
                method.invoke(manager, displayId, time, USER_ACTIVITY_EVENT_OTHER, 0);
                return;
            }
            method.invoke(manager, time, USER_ACTIVITY_EVENT_OTHER, 0);
        } catch (ReflectiveOperationException e) {
            Ln.e("Could not invoke method", e);
        }
    }

    private Method getWakeUpMethod() throws NoSuchMethodException {
        if (wakeUpMethod == null) {
            Class<?> cls = manager.getClass();
            try {
                // API 29+: wakeUp(long time, int reason, String details, String opPackageName)
                wakeUpMethod = cls.getMethod("wakeUp", long.class, int.class, String.class, String.class);
                wakeUpMethodVersion = 0;
            } catch (NoSuchMethodException e1) {
                try {
                    // API 28: wakeUp(long time, String reason, String opPackageName)
                    wakeUpMethod = cls.getMethod("wakeUp", long.class, String.class, String.class);
                    wakeUpMethodVersion = 1;
                } catch (NoSuchMethodException e2) {
                    // 兜底: wakeUp(long time)
                    wakeUpMethod = cls.getMethod("wakeUp", long.class);
                    wakeUpMethodVersion = 2;
                }
            }
        }
        return wakeUpMethod;
    }

    /**
     * 反射命中的 wakeUp 重载，-1 表示未找到。
     */
    public int resolveWakeUpVariant() {
        try {
            getWakeUpMethod();
        } catch (NoSuchMethodException e) {
            return -1;
        }
        return wakeUpMethodVersion;
    }

    /**
     * @return 反射调用是否发出；客户端 AppOps/Settings 读失败仍视为已发出，需轮询 isScreenOn
     */
    public boolean wakeUp() {
        return wakeUp(DEFAULT_WAKE_DETAILS);
    }

    /**
     * @param details 透传给 PowerManagerService 的唤醒标识，null/空串回退默认值
     * @return 反射调用是否发出；客户端 AppOps/Settings 读失败仍视为已发出，需轮询 isScreenOn
     */
    public boolean wakeUp(String details) {
        String wakeDetails = (details != null && !details.isEmpty()) ? details : DEFAULT_WAKE_DETAILS;
        try {
            Method method = getWakeUpMethod();
            long time = SystemClock.uptimeMillis();
            switch (wakeUpMethodVersion) {
                case 0:
                    method.invoke(manager, time, WAKE_REASON_APPLICATION, wakeDetails, FakeContext.PACKAGE_NAME);
                    return true;
                case 1:
                    method.invoke(manager, time, wakeDetails, FakeContext.PACKAGE_NAME);
                    return true;
                default:
                    method.invoke(manager, time);
                    return true;
            }
        } catch (InvocationTargetException e) {
            return handlePowerInvokeError("wakeUp", e);
        } catch (ReflectiveOperationException e) {
            Ln.e("Could not invoke wakeUp", e);
            return false;
        }
    }

    /** API 36+：只唤醒 displayId 所在的电源组 */
    public boolean wakeUp(int displayId) {
        try {
            if (wakeUpWithDisplayIdMethod == null) {
                wakeUpWithDisplayIdMethod = manager.getClass().getMethod("wakeUpWithDisplayId",
                        long.class, int.class, String.class, String.class, int.class);
            }
            wakeUpWithDisplayIdMethod.invoke(manager, SystemClock.uptimeMillis(), WAKE_REASON_APPLICATION,
                    "maameow:wake", FakeContext.PACKAGE_NAME, displayId);
            return true;
        } catch (InvocationTargetException e) {
            return handlePowerInvokeError("wakeUpWithDisplayId", e);
        } catch (ReflectiveOperationException e) {
            Ln.e("Could not invoke wakeUpWithDisplayId", e);
            return false;
        }
    }

    private Method getGoToSleepMethod() throws NoSuchMethodException {
        if (goToSleepMethod == null) {
            Class<?> cls = manager.getClass();
            try {
                // goToSleep(long time, int reason, int flags)
                goToSleepMethod = cls.getMethod("goToSleep", long.class, int.class, int.class);
                goToSleepMethodVersion = 0;
            } catch (NoSuchMethodException e1) {
                // goToSleep(long time)
                goToSleepMethod = cls.getMethod("goToSleep", long.class);
                goToSleepMethodVersion = 1;
            }
        }
        return goToSleepMethod;
    }

    /**
     * @return 反射调用是否发出；客户端 AppOps/Settings 读失败仍视为已发出，需轮询 isScreenOn
     */
    public boolean goToSleep() {
        try {
            Method method = getGoToSleepMethod();
            long time = SystemClock.uptimeMillis();
            if (goToSleepMethodVersion == 0) {
                method.invoke(manager, time, GO_TO_SLEEP_REASON_APPLICATION, 0);
            } else {
                method.invoke(manager, time);
            }
            return true;
        } catch (InvocationTargetException e) {
            return handlePowerInvokeError("goToSleep", e);
        } catch (ReflectiveOperationException e) {
            Ln.e("Could not invoke goToSleep", e);
            return false;
        }
    }

    // ───────────────── shutdown ─────────────────

    /** shutdown(confirm, reason, wait)：不弹确认，不等关机完成就返回 */
    public boolean shutdown() {
        try {
            if (shutdownMethod == null) {
                shutdownMethod = manager.getClass().getMethod("shutdown", boolean.class, String.class, boolean.class);
            }
            shutdownMethod.invoke(manager, false, SHUTDOWN_REASON_USER_REQUESTED, false);
            return true;
        } catch (InvocationTargetException e) {
            return handlePowerInvokeError("shutdown", e);
        } catch (ReflectiveOperationException e) {
            Ln.e("Could not invoke shutdown", e);
            return false;
        }
    }

    // ───────────────── wakeLock ─────────────────

    /** 优先匹配 AOSP 6~8 参标准签名（取参数最多的版本），不匹配时再按前 4 个参数类型兜底 */
    private Method getAcquireWakeLockMethod() throws NoSuchMethodException {
        if (acquireWakeLockMethod == null) {
            Method aosp = null;
            Method other = null;
            for (Method m : manager.getClass().getMethods()) {
                Class<?>[] t = m.getParameterTypes();
                if (!"acquireWakeLock".equals(m.getName()) || t.length < 4 || t[0] != IBinder.class
                        || t[1] != int.class || t[2] != String.class || t[3] != String.class) {
                    continue;
                }
                if (isAospAcquireWakeLock(t)) {
                    if (aosp == null || t.length > aosp.getParameterTypes().length) aosp = m;
                } else if (other == null || t.length > other.getParameterTypes().length) {
                    other = m;
                }
            }
            Method found = aosp != null ? aosp : other;
            if (found == null) throw new NoSuchMethodException("IPowerManager.acquireWakeLock(IBinder, int, String, String, ...)");
            acquireWakeLockMethod = found;
        }
        return acquireWakeLockMethod;
    }

    private static boolean isAospAcquireWakeLock(Class<?>[] t) {
        if (t.length < 6 || t.length > 8 || t[4] != WorkSource.class || t[5] != String.class) return false;
        if (t.length >= 7 && t[6] != int.class) return false;
        return t.length < 8 || "android.os.IWakeLockCallback".equals(t[7].getName());
    }

    /** 按参数类型依次填入 tag/packageName 与 flags/displayId，多余参数填默认值 */
    public void acquireWakeLock(IBinder lock, int flags, String tag, String packageName)
            throws ReflectiveOperationException {
        Method method = getAcquireWakeLockMethod();
        Class<?>[] types = method.getParameterTypes();
        Object[] args = new Object[types.length];
        int strings = 0;
        int ints = 0;
        for (int i = 0; i < types.length; i++) {
            Class<?> t = types[i];
            if (t == IBinder.class) {
                args[i] = lock;
            } else if (t == String.class) {
                args[i] = switch (strings++) {
                    case 0 -> tag;
                    case 1 -> packageName;
                    default -> null;
                };
            } else if (t == int.class) {
                args[i] = switch (ints++) {
                    case 0 -> flags;
                    case 1 -> Display.INVALID_DISPLAY;
                    default -> 0;
                };
            } else if (t == long.class) {
                args[i] = 0L;
            } else if (t == boolean.class) {
                args[i] = false;
            }
        }
        method.invoke(manager, args);
    }

    public void releaseWakeLock(IBinder lock) throws ReflectiveOperationException {
        if (releaseWakeLockMethod == null) {
            releaseWakeLockMethod = manager.getClass().getMethod("releaseWakeLock", IBinder.class, int.class);
        }
        releaseWakeLockMethod.invoke(manager, lock, 0);
    }
}
