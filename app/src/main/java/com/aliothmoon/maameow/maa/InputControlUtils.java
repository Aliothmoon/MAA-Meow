package com.aliothmoon.maameow.maa;

import android.os.RemoteException;
import android.os.SystemClock;
import android.view.Display;
import android.view.InputDevice;
import android.view.InputEvent;
import android.view.KeyCharacterMap;
import android.view.KeyEvent;
import android.view.MotionEvent;

import com.aliothmoon.maameow.ITouchEventCallback;
import com.aliothmoon.maameow.constant.TextInjectResult;
import com.aliothmoon.maameow.third.Ln;
import com.aliothmoon.maameow.third.wrappers.InputManager;
import com.aliothmoon.maameow.third.wrappers.ServiceManager;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;


/**
 * 多指触控与按键注入：{@link TouchPointerSequence} 规划事件，{@link TouchInjectionSession} 按屏维护槽位
 */
public final class InputControlUtils {

    public static final int SINGLE_CONTACT = 0;
    private static final String TAG = "InputControlUtils";
    private static final int DEFAULT_DEVICE_ID = 0;
    private static final int DEFAULT_SOURCE = InputDevice.SOURCE_TOUCHSCREEN;
    private static final long KEY_LOG_COOLDOWN_MS = 3_000L;
    private static final long DUMPSYS_RECOVERY_TIMEOUT_MS = 800L;
    private static final MotionEvent.PointerProperties[] POINTER_PROPERTIES =
            new MotionEvent.PointerProperties[TouchPointerSequence.MAX_CONTACTS];
    private static final MotionEvent.PointerCoords[] POINTER_COORDS =
            new MotionEvent.PointerCoords[TouchPointerSequence.MAX_CONTACTS];
    private static final ThreadLocal<String> LAST_FAILURE_OVERRIDE = new ThreadLocal<>();
    private static final Map<String, Long> KEY_FAILURE_LOG_TIMES = new HashMap<>();
    private static InputManager manager;
    private static volatile ITouchEventCallback touchCallback;

    static {
        for (int i = 0; i < TouchPointerSequence.MAX_CONTACTS; i++) {
            MotionEvent.PointerProperties props = new MotionEvent.PointerProperties();
            props.toolType = MotionEvent.TOOL_TYPE_FINGER;
            POINTER_PROPERTIES[i] = props;
            POINTER_COORDS[i] = new MotionEvent.PointerCoords();
        }
    }

    private static final TouchInjectionSession TOUCH_SESSION = new TouchInjectionSession(
            new TouchTransport() {
                @Override
                public InjectResult injectMotion(
                        int displayId,
                        long downTimeMs,
                        long eventTimeMs,
                        int actionMasked,
                        int changingIndex,
                        List<TouchPointerSequence.Pointer> pointers,
                        int flags,
                        boolean waitForFinish
                ) {
                    boolean isUp = actionMasked == TouchPointerSequence.ACTION_UP
                            || actionMasked == TouchPointerSequence.ACTION_POINTER_UP;
                    int action = encodeAction(actionMasked, changingIndex);
                    int liftingIndex = isUp ? changingIndex : -1;
                    int mode = waitForFinish
                            ? InputManager.INJECT_INPUT_EVENT_MODE_WAIT_FOR_FINISH
                            : InputManager.INJECT_INPUT_EVENT_MODE_ASYNC;
                    MotionEvent event = obtainEvent(
                            pointers, downTimeMs, eventTimeMs, action, liftingIndex, flags);
                    long startMs = SystemClock.uptimeMillis();
                    boolean ok = inject(event, displayId, mode, changingIndex);
                    long elapsedMs = SystemClock.uptimeMillis() - startMs;
                    String failure = ok ? null : getLastInjectFailure();
                    return new InjectResult(ok, failure, elapsedMs);
                }

                @Override
                public List<Integer> queryStuckPointers(int displayId) {
                    InputDispatcherSnapshot snapshot =
                            InputVerifierDump.captureSnapshot(displayId, DUMPSYS_RECOVERY_TIMEOUT_MS);
                    if (snapshot == null) {
                        return Collections.emptyList();
                    }
                    return snapshot.getStuckPointerIds();
                }

                @Override
                public long uptimeMillis() {
                    return SystemClock.uptimeMillis();
                }

                @Override
                public void logWarn(String message) {
                    Ln.w(TAG + ": " + message);
                }

                @Override
                public void logInfo(String message) {
                    Ln.i(TAG + ": " + message);
                }
            }
    );

    private InputControlUtils() {
    }

    private static InputManager getManager() {
        if (manager == null) {
            manager = ServiceManager.getInputManager();
        }
        return manager;
    }

    public static String getLastInjectFailure() {
        String override = LAST_FAILURE_OVERRIDE.get();
        if (override != null) {
            return override;
        }
        InputManager current = manager;
        return current != null ? current.getLastInjectFailure() : null;
    }

    public static void resetDisplayDiagnostics(int displayId) {
        TOUCH_SESSION.resetDiagnostics(displayId);
    }

    public static TouchDiagnostics consumeDisplayDiagnostics(int displayId) {
        return TOUCH_SESSION.consumeDiagnostics(displayId);
    }

    /** liftingIndex 为抬起手指（压力置 0），无则传 -1 */
    private static MotionEvent obtainEvent(List<TouchPointerSequence.Pointer> pointers,
                                           long downTimeMs,
                                           long eventTimeMs,
                                           int action,
                                           int liftingIndex,
                                           int flags) {
        boolean cancel = (action & MotionEvent.ACTION_MASK) == MotionEvent.ACTION_CANCEL;
        int n = pointers.size();
        for (int i = 0; i < n; i++) {
            TouchPointerSequence.Pointer p = pointers.get(i);
            POINTER_PROPERTIES[i].id = p.getContact();
            MotionEvent.PointerCoords coord = POINTER_COORDS[i];
            coord.x = Math.max(0, p.getX());
            coord.y = Math.max(0, p.getY());
            coord.pressure = (cancel || i == liftingIndex) ? 0.0f : 1.0f;
            coord.size = 1.0f;
        }
        return MotionEvent.obtain(
                downTimeMs, eventTimeMs, action,
                n, POINTER_PROPERTIES, POINTER_COORDS,
                0, 0,
                1.0f, 1.0f,
                DEFAULT_DEVICE_ID, 0, DEFAULT_SOURCE, flags
        );
    }

    /**
     * reportIndex 为本次事件发生变化的手指，触控预览只上报这一根
     */
    private static boolean inject(MotionEvent event, int displayId, int mode, int reportIndex) {
        LAST_FAILURE_OVERRIDE.remove();
        try {
            if (!setDisplayId(event, displayId)) {
                LAST_FAILURE_OVERRIDE.set(InputManager.FAILURE_SET_DISPLAY_ID);
                return false;
            }
            // 触控预览只画虚拟屏；主屏不上报，解锁回放的轨迹等价于凭证
            if (displayId != Display.DEFAULT_DISPLAY) {
                notifyTouchCallback(event, reportIndex);
            }
            return getManager().injectInputEvent(event, mode);
        } finally {
            event.recycle();
        }
    }

    public static void setTouchCallback(ITouchEventCallback callback) {
        touchCallback = callback;
    }

    private static void notifyTouchCallback(MotionEvent event, int index) {
        ITouchEventCallback callback = touchCallback;
        if (callback == null) {
            return;
        }
        try {
            callback.onCallback(Math.round(event.getX(index)), Math.round(event.getY(index)),
                    event.getActionMasked(), event.getPointerId(index));
        } catch (RemoteException | RuntimeException e) {
            touchCallback = null;
            Ln.w(TAG + ": touch callback failed, clearing registration", e);
        }
    }

    @SuppressWarnings("BooleanMethodIsAlwaysInverted")
    private static boolean setDisplayId(InputEvent event, int displayId) {
        // KeyEvent 默认 INVALID_DISPLAY(-1)，不显式设置会被路由到当前焦点屏
        return InputManager.setDisplayId(event, displayId);
    }

    private static int encodeAction(int masked, int index) {
        if (masked == TouchPointerSequence.ACTION_POINTER_DOWN
                || masked == TouchPointerSequence.ACTION_POINTER_UP) {
            return masked | (index << MotionEvent.ACTION_POINTER_INDEX_SHIFT);
        }
        return masked;
    }

    public static boolean down(int x, int y, int contact, int displayId) {
        return TOUCH_SESSION.apply(TouchPointerSequence.Kind.Down, x, y, contact, displayId);
    }

    public static boolean move(int x, int y, int contact, int displayId) {
        return TOUCH_SESSION.apply(TouchPointerSequence.Kind.Move, x, y, contact, displayId);
    }

    public static boolean up(int x, int y, int contact, int displayId) {
        return TOUCH_SESSION.apply(TouchPointerSequence.Kind.Up, x, y, contact, displayId);
    }

    public static void cancel(int displayId) {
        TOUCH_SESSION.cancel(displayId);
    }

    public static boolean keyDown(int keyCode, int displayId) {
        long downTime = SystemClock.uptimeMillis();
        KeyEvent keyEvent = new KeyEvent(downTime, downTime, KeyEvent.ACTION_DOWN, keyCode, 0);
        return injectKeyEventWithMode(
                keyEvent, displayId, InputManager.INJECT_INPUT_EVENT_MODE_WAIT_FOR_FINISH, "KEY_DOWN");
    }

    public static boolean keyUp(int keyCode, int displayId) {
        long upTime = SystemClock.uptimeMillis();
        KeyEvent keyEvent = new KeyEvent(upTime, upTime, KeyEvent.ACTION_UP, keyCode, 0);
        return injectKeyEventWithMode(
                keyEvent, displayId, InputManager.INJECT_INPUT_EVENT_MODE_ASYNC, "KEY_UP");
    }

    public static boolean sendKey(int keyCode, int metaState, int displayId) {
        long downTime = SystemClock.uptimeMillis();
        KeyEvent down = new KeyEvent(
                downTime, downTime, KeyEvent.ACTION_DOWN, keyCode, 0, metaState,
                KeyCharacterMap.VIRTUAL_KEYBOARD, 0, 0, InputDevice.SOURCE_KEYBOARD
        );
        boolean downOk = injectKeyEventWithMode(
                down, displayId, InputManager.INJECT_INPUT_EVENT_MODE_WAIT_FOR_FINISH, "SEND_KEY_DOWN");
        if (!downOk && InputManager.FAILURE_SET_DISPLAY_ID.equals(getLastInjectFailure())) {
            return false;
        }
        long upTime = SystemClock.uptimeMillis();
        KeyEvent up = new KeyEvent(
                downTime, upTime, KeyEvent.ACTION_UP, keyCode, 0, metaState,
                KeyCharacterMap.VIRTUAL_KEYBOARD, 0, 0, InputDevice.SOURCE_KEYBOARD
        );
        // DOWN 超时返回 false 时事件可能已送达，仍补发 UP 防卡键
        boolean upOk = injectKeyEvent(up, displayId);
        return downOk && upOk;
    }

    public static int injectAsciiText(String text, int displayId) {
        if (text == null || text.isEmpty() || !isPrintableAscii(text)) {
            return TextInjectResult.UNMAPPABLE;
        }
        KeyCharacterMap kcm = KeyCharacterMap.load(KeyCharacterMap.VIRTUAL_KEYBOARD);
        KeyEvent[] events = kcm.getEvents(text.toCharArray());
        if (events == null || events.length == 0) {
            return TextInjectResult.UNMAPPABLE;
        }
        for (KeyEvent ev : events) {
            int action = ev.getAction();
            if (action != KeyEvent.ACTION_DOWN && action != KeyEvent.ACTION_UP) {
                return TextInjectResult.UNMAPPABLE;
            }
        }
        Map<Integer, Long> pressedDownTimes = new LinkedHashMap<>();
        for (KeyEvent ev : events) {
            long now = SystemClock.uptimeMillis();
            int action = ev.getAction();
            int keyCode = ev.getKeyCode();
            long downTime;
            if (action == KeyEvent.ACTION_DOWN) {
                downTime = now;
                pressedDownTimes.put(keyCode, now);
            } else {
                Long recorded = pressedDownTimes.remove(keyCode);
                downTime = recorded != null ? recorded : now;
            }
            KeyEvent stamped = new KeyEvent(
                    downTime, now, action, keyCode, ev.getRepeatCount(),
                    ev.getMetaState(), ev.getDeviceId(), ev.getScanCode(),
                    ev.getFlags(), InputDevice.SOURCE_KEYBOARD
            );
            if (!injectKeyEvent(stamped, displayId)) {
                releasePressedKeys(pressedDownTimes, displayId);
                return TextInjectResult.FAILED;
            }
        }
        return TextInjectResult.OK;
    }

    // Virtual.kcm 会把重音符映射为死键、\r 映射为回车
    private static boolean isPrintableAscii(String text) {
        for (int i = 0, n = text.length(); i < n; i++) {
            char c = text.charAt(i);
            if (c != '\n' && c != '\t' && (c < 0x20 || c > 0x7E)) {
                return false;
            }
        }
        return true;
    }

    private static void releasePressedKeys(Map<Integer, Long> pressedDownTimes, int displayId) {
        List<Map.Entry<Integer, Long>> remaining = new ArrayList<>(pressedDownTimes.entrySet());
        for (int i = remaining.size() - 1; i >= 0; i--) {
            Map.Entry<Integer, Long> entry = remaining.get(i);
            long now = SystemClock.uptimeMillis();
            KeyEvent up = new KeyEvent(
                    entry.getValue(), now, KeyEvent.ACTION_UP, entry.getKey(), 0, 0,
                    KeyCharacterMap.VIRTUAL_KEYBOARD, 0, 0, InputDevice.SOURCE_KEYBOARD
            );
            injectKeyEvent(up, displayId);
        }
        pressedDownTimes.clear();
    }

    private static boolean injectKeyEvent(KeyEvent event, int displayId) {
        return injectKeyEventWithMode(
                event, displayId, InputManager.INJECT_INPUT_EVENT_MODE_WAIT_FOR_FINISH, "KEY");
    }

    private static boolean injectKeyEventWithMode(KeyEvent event, int displayId, int mode, String label) {
        LAST_FAILURE_OVERRIDE.remove();
        if (!setDisplayId(event, displayId)) {
            LAST_FAILURE_OVERRIDE.set(InputManager.FAILURE_SET_DISPLAY_ID);
            logKeyFailureRateLimited(displayId, label, InputManager.FAILURE_SET_DISPLAY_ID);
            return false;
        }
        boolean ok = getManager().injectInputEvent(event, mode);
        if (!ok) {
            logKeyFailureRateLimited(displayId, label, getLastInjectFailure());
        }
        return ok;
    }

    // 节流且不记 keyCode，避免 PIN 数字与位数进入 logcat
    private static void logKeyFailureRateLimited(int displayId, String label, String reason) {
        long now = SystemClock.uptimeMillis();
        String key = displayId + ":" + label;
        synchronized (KEY_FAILURE_LOG_TIMES) {
            Long last = KEY_FAILURE_LOG_TIMES.get(key);
            if (last != null && now - last < KEY_LOG_COOLDOWN_MS) {
                return;
            }
            KEY_FAILURE_LOG_TIMES.put(key, now);
        }
        Ln.w(TAG + ": display=" + displayId + " action=" + label + " inject failed reason="
                + (reason != null ? reason : "unknown"));
    }
}
