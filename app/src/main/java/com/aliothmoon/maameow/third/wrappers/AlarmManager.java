package com.aliothmoon.maameow.third.wrappers;

import android.app.IAlarmListener;
import android.app.PendingIntent;
import android.os.IBinder;
import android.os.IInterface;
import android.os.WorkSource;

import java.lang.reflect.Method;

/** 基于 IAlarmListener 的闹钟封装（调用方进程退出时闹钟随 Binder 死亡自动撤销） */
public final class AlarmManager {

    private final IInterface manager;
    private Method setMethod;
    private Method removeMethod;

    private AlarmManager(IInterface manager) {
        this.manager = manager;
    }

    static AlarmManager create() {
        return new AlarmManager(ServiceManager.getService("alarm", "android.app.IAlarmManager"));
    }

    public IBinder asBinder() {
        return manager.asBinder();
    }

    /** 优先精确匹配 AOSP 标准签名，找不到再按参数前缀兜底扫描 */
    private Method getSetMethod() throws NoSuchMethodException {
        if (setMethod == null) {
            try {
                setMethod = manager.getClass().getMethod("set", String.class, int.class, long.class, long.class,
                        long.class, int.class, PendingIntent.class, IAlarmListener.class, String.class,
                        WorkSource.class, android.app.AlarmManager.AlarmClockInfo.class);
                return setMethod;
            } catch (NoSuchMethodException ignored) {
            }
            Method found = null;
            for (Method m : manager.getClass().getMethods()) {
                Class<?>[] t = m.getParameterTypes();
                if (!"set".equals(m.getName()) || t.length <= 2 || t[0] != String.class || t[1] != int.class
                        || !hasParam(t, IAlarmListener.class)) {
                    continue;
                }
                if (found == null || t.length > found.getParameterTypes().length) found = m;
            }
            if (found == null) throw new NoSuchMethodException("IAlarmManager.set(..., IAlarmListener, ...)");
            setMethod = found;
        }
        return setMethod;
    }

    private Method getRemoveMethod() throws NoSuchMethodException {
        if (removeMethod == null) {
            try {
                removeMethod = manager.getClass().getMethod("remove", PendingIntent.class, IAlarmListener.class);
                return removeMethod;
            } catch (NoSuchMethodException ignored) {
            }
            for (Method m : manager.getClass().getMethods()) {
                if ("remove".equals(m.getName()) && hasParam(m.getParameterTypes(), IAlarmListener.class)) {
                    removeMethod = m;
                    break;
                }
            }
            if (removeMethod == null) throw new NoSuchMethodException("IAlarmManager.remove(..., IAlarmListener)");
        }
        return removeMethod;
    }

    /** flags 传 0：调用方为 core uid（如 shell）时系统会自动补上 FLAG_ALLOW_WHILE_IDLE_UNRESTRICTED */
    public void set(String callingPackage, int type, long triggerAtMs, IAlarmListener listener, String tag)
            throws ReflectiveOperationException {
        Method method = getSetMethod();
        Class<?>[] types = method.getParameterTypes();
        Object[] args = new Object[types.length];
        int strings = 0;
        int ints = 0;
        int longs = 0;
        for (int i = 0; i < types.length; i++) {
            Class<?> t = types[i];
            if (t == String.class) args[i] = strings++ == 0 ? callingPackage : tag;
            else if (t == int.class) args[i] = ints++ == 0 ? type : 0;
            else if (t == long.class) args[i] = longs++ == 0 ? triggerAtMs : 0L;
            else if (t == boolean.class) args[i] = false;
            else if (t.isInstance(listener)) args[i] = listener;
        }
        method.invoke(manager, args);
    }

    public void remove(IAlarmListener listener) throws ReflectiveOperationException {
        Method method = getRemoveMethod();
        Class<?>[] types = method.getParameterTypes();
        Object[] args = new Object[types.length];
        for (int i = 0; i < types.length; i++) {
            Class<?> t = types[i];
            if (t.isInstance(listener)) args[i] = listener;
            else if (t == int.class) args[i] = 0;
            else if (t == long.class) args[i] = 0L;
            else if (t == boolean.class) args[i] = false;
        }
        method.invoke(manager, args);
    }

    private static boolean hasParam(Class<?>[] types, Class<?> type) {
        for (Class<?> t : types) {
            if (t == type) return true;
        }
        return false;
    }
}
