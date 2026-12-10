package com.aliothmoon.maameow.third.wrappers;

import android.annotation.SuppressLint;
import android.view.Display;
import android.view.InputEvent;
import android.view.MotionEvent;

import androidx.annotation.RequiresApi;
import com.aliothmoon.maameow.constant.AndroidVersions;
import com.aliothmoon.maameow.third.FakeContext;
import com.aliothmoon.maameow.third.Ln;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;

@SuppressLint("PrivateApi,DiscouragedPrivateApi")
public final class InputManager {

    public static final int INJECT_INPUT_EVENT_MODE_ASYNC = 0;
    public static final int INJECT_INPUT_EVENT_MODE_WAIT_FOR_RESULT = 1;
    public static final int INJECT_INPUT_EVENT_MODE_WAIT_FOR_FINISH = 2;
    public static final String FAILURE_RETURNED_FALSE = "returned_false";
    public static final String FAILURE_SECURITY_INJECT_EVENTS = "security_inject_events";
    public static final String FAILURE_SECURITY_OTHER = "security_other";
    public static final String FAILURE_SET_DISPLAY_ID = "set_display_id_failed";
    private static final String FAILURE_NULL_MANAGER = "null_manager";
    private static volatile Method injectInputEventMethod;
    private static volatile Method setDisplayIdMethod;
    private static volatile boolean setDisplayIdUnsupported;
    private static Method setActionButtonMethod;
    private static Method addUniqueIdAssociationByPortMethod;
    private static Method removeUniqueIdAssociationByPortMethod;
    private final android.hardware.input.InputManager manager;
    private final ThreadLocal<String> lastInjectFailure = new ThreadLocal<>();
    private long lastPermissionLogDate;

    private InputManager(android.hardware.input.InputManager manager) {
        this.manager = manager;
    }

    static InputManager create() {
        android.hardware.input.InputManager manager = (android.hardware.input.InputManager) FakeContext.get()
                .getSystemService(FakeContext.INPUT_SERVICE);
        return new InputManager(manager);
    }

    private static Method getInjectInputEventMethod() throws NoSuchMethodException {
        if (injectInputEventMethod == null) {
            injectInputEventMethod = android.hardware.input.InputManager.class.getMethod("injectInputEvent", InputEvent.class, int.class);
        }
        return injectInputEventMethod;
    }

    private static Method getSetDisplayIdMethod() throws NoSuchMethodException {
        if (setDisplayIdMethod == null) {
            setDisplayIdMethod = InputEvent.class.getMethod("setDisplayId", int.class);
        }
        return setDisplayIdMethod;
    }

    public static boolean setDisplayId(InputEvent inputEvent, int displayId) {
        if (setDisplayIdUnsupported) {
            return displayId == Display.DEFAULT_DISPLAY;
        }
        try {
            Method method = getSetDisplayIdMethod();
            method.invoke(inputEvent, displayId);
            return true;
        } catch (NoSuchMethodException e) {
            setDisplayIdUnsupported = true;
            if (displayId == Display.DEFAULT_DISPLAY) {
                return true;
            }
            Ln.e("Cannot associate a display id to the input event", e);
            return false;
        } catch (ReflectiveOperationException e) {
            Ln.e("Cannot associate a display id to the input event", e);
            // 主屏退回不设屏直接注入
            return displayId == Display.DEFAULT_DISPLAY;
        }
    }

    private static Method getSetActionButtonMethod() throws NoSuchMethodException {
        if (setActionButtonMethod == null) {
            setActionButtonMethod = MotionEvent.class.getMethod("setActionButton", int.class);
        }
        return setActionButtonMethod;
    }

    public static boolean setActionButton(MotionEvent motionEvent, int actionButton) {
        try {
            Method method = getSetActionButtonMethod();
            method.invoke(motionEvent, actionButton);
            return true;
        } catch (ReflectiveOperationException e) {
            Ln.e("Cannot set action button on MotionEvent", e);
            return false;
        }
    }

    private static Method getAddUniqueIdAssociationByPortMethod() throws NoSuchMethodException {
        if (addUniqueIdAssociationByPortMethod == null) {
            addUniqueIdAssociationByPortMethod = android.hardware.input.InputManager.class.getMethod(
                    "addUniqueIdAssociationByPort", String.class, String.class);
        }
        return addUniqueIdAssociationByPortMethod;
    }

    private static Method getRemoveUniqueIdAssociationByPortMethod() throws NoSuchMethodException {
        if (removeUniqueIdAssociationByPortMethod == null) {
            removeUniqueIdAssociationByPortMethod = android.hardware.input.InputManager.class.getMethod(
                    "removeUniqueIdAssociationByPort", String.class);
        }
        return removeUniqueIdAssociationByPortMethod;
    }

    public String getLastInjectFailure() {
        return lastInjectFailure.get();
    }

    public boolean injectInputEvent(InputEvent inputEvent, int mode) {
        lastInjectFailure.remove();
        if (manager == null) {
            lastInjectFailure.set(FAILURE_NULL_MANAGER);
            Ln.e("InputManager service is null");
            return false;
        }
        try {
            Method method = getInjectInputEventMethod();
            boolean ok = (boolean) method.invoke(manager, inputEvent, mode);
            if (!ok) {
                lastInjectFailure.set(FAILURE_RETURNED_FALSE);
            }
            return ok;
        } catch (ReflectiveOperationException e) {
            if (e instanceof InvocationTargetException) {
                Throwable cause = e.getCause();
                if (cause instanceof SecurityException) {
                    String message = cause.getMessage();
                    if (message != null && message.contains("INJECT_EVENTS permission")) {
                        lastInjectFailure.set(FAILURE_SECURITY_INJECT_EVENTS);
                        // Do not flood the console, limit to one permission error log every 3 seconds
                        long now = System.currentTimeMillis();
                        if (lastPermissionLogDate <= now - 3000) {
                            Ln.e(message);
                            Ln.e("Make sure you have enabled \"USB debugging (Security Settings)\" and then rebooted your device.");
                            lastPermissionLogDate = now;
                        }
                        // Do not print the stack trace
                        return false;
                    }
                    lastInjectFailure.set(FAILURE_SECURITY_OTHER);
                } else {
                    lastInjectFailure.set("throw:" + (cause != null ? cause.getClass().getSimpleName() : "unknown"));
                }
            } else {
                lastInjectFailure.set("reflect:" + e.getClass().getSimpleName());
            }
            Ln.e("Could not invoke method", e);
            return false;
        }
    }

    @RequiresApi(AndroidVersions.API_35_ANDROID_15)
    public void addUniqueIdAssociationByPort(String inputPort, String uniqueId) {
        try {
            Method method = getAddUniqueIdAssociationByPortMethod();
            method.invoke(manager, inputPort, uniqueId);
        } catch (ReflectiveOperationException e) {
            Ln.e("Cannot add unique id association by port", e);
        }
    }

    @RequiresApi(AndroidVersions.API_35_ANDROID_15)
    public void removeUniqueIdAssociationByPort(String inputPort) {
        try {
            Method method = getRemoveUniqueIdAssociationByPortMethod();
            method.invoke(manager, inputPort);
        } catch (ReflectiveOperationException e) {
            Ln.e("Cannot remove unique id association by port", e);
        }
    }
}
