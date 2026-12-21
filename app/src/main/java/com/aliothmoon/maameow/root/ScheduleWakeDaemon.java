package com.aliothmoon.maameow.root;

import android.annotation.SuppressLint;
import android.app.IAlarmCompleteListener;
import android.app.IAlarmListener;
import android.content.IContentProvider;
import android.os.Binder;
import android.os.Build;
import android.os.Bundle;
import android.os.FileObserver;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.IBinder;
import android.os.Looper;
import android.os.Process;
import android.os.RemoteException;
import android.os.SystemClock;
import android.util.Log;

import com.aliothmoon.maameow.BuildConfig;
import com.aliothmoon.maameow.schedule.ScheduleWakeActivity;
import com.aliothmoon.maameow.third.wrappers.ActivityManager;
import com.aliothmoon.maameow.third.wrappers.ServiceManager;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.channels.OverlappingFileLockException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.StandardOpenOption;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.HashSet;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/**
 * 定时唤醒守护进程（shell uid 2000 独立进程）：在原生闹钟被系统冻结或清理拦截时兜底触发定时任务。
 * 以 com.android.shell 名义注册 IAlarmListener（core uid 免精确闹钟权限且穿透 Doze），
 * 优先通过 ContentProvider 静默触发，失败时拉起透明 ScheduleWakeActivity 解冻进程后重试。
 */
public final class ScheduleWakeDaemon {

    private static final String TAG = "MaaSchedDaemon";

    public static final String METHOD_TRIGGER = "schedule_trigger";
    public static final String KEY_STRATEGY_ID = "strategy_id";
    public static final String KEY_SCHEDULED_TIME = "scheduled_time";
    public static final String KEY_VIA = "via";
    public static final String KEY_RESULT = "result";
    public static final String KEY_ERROR = "error";
    public static final String KEY_DEADLINE = "deadline";
    public static final String VIA_PROVIDER = "daemon";
    public static final String VIA_ACTIVITY = "daemon_activity";
    public static final int RESULT_CLAIMED = 1;
    public static final int RESULT_ALREADY_STARTED = 2;
    public static final int RESULT_STOP = 3;
    public static final int RESULT_FAILED = 4;

    private static final int CALL_UNAVAILABLE = -1;
    private static final int CALL_TIMEOUT = -2;
    private static final int CALL_ERROR = -3;

    private static final long WAKE_LOCK_CAP_MS = 5 * 60_000L;
    private static final long TEMP_ALLOWLIST_MS = 30_000L;
    private static final long PROVIDER_TIMEOUT_MS = 20_000L;
    private static final long COMMAND_TIMEOUT_MS = 10_000L;
    private static final long RELOAD_DEBOUNCE_MS = 300L;
    private static final long LOG_MAX_BYTES = 256 * 1024L;
    private static final long EARLY_WAIT_MAX_MS = 10 * 60_000L;
    private static final long RECOVER_POLL_MS = 2_000L;
    private static final int RECOVER_MAX_ATTEMPTS = 90;
    /** 服务注册到进程就绪还有一段，zygote 重启也不重置 sys.boot_completed，只能等 */
    private static final long RECOVER_SETTLE_MS = 60_000L;
    private static final String[] RECOVER_SERVICES = {"alarm", "power", "activity", "window"};

    private static final String PACKAGE_NAME = BuildConfig.APPLICATION_ID;
    private static final String AUTHORITY = PACKAGE_NAME + RootServiceBootstrapRegistry.AUTHORITY_SUFFIX;
    private static final File DEV_NULL = new File("/dev/null");
    private static final String SHELL_PACKAGE = "com.android.shell";
    private static final String ALARM_TAG = "maameow:sched_wake";

    private final File dir;
    private final File logFile;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final Handler worker;
    private final ExecutorService callExecutor = Executors.newCachedThreadPool(r -> {
        Thread t = new Thread(r, "sched-call");
        t.setDaemon(true);
        return t;
    });
    @SuppressLint("SimpleDateFormat")
    private final SimpleDateFormat logTime = new SimpleDateFormat("MM-dd HH:mm:ss.SSS", Locale.US);
    private final Runnable planChanged = () -> wake(null, false);
    private final Runnable recoverTask = this::recover;

    private String lastPlanText;
    private final Set<String> handled = new HashSet<>();
    private IBinder watchedAlarmService;
    private int recoverAttempts;
    private boolean recovering;
    private long ringNotBeforeElapsed;
    private IBinder deferredLock;
    private boolean deferredMayWait;
    private final Runnable deferredWake = () -> {
        IBinder lock = deferredLock;
        deferredLock = null;
        wake(lock, deferredMayWait);
    };

    private FileChannel lockChannel;
    @SuppressWarnings("FieldCanBeLocal")
    private FileLock lock;
    // FileObserver 内部为弱引用，需持有强引用避免被 GC 回收
    private FileObserver observer;

    private final IAlarmListener.Stub listener = new IAlarmListener.Stub() {
        @Override
        public void doAlarm(IAlarmCompleteListener callback) {
            // 系统闹钟投递锁默认 5 秒超时，先申请自己的唤醒锁再回调 alarmComplete
            IBinder wakeLock = acquireWakeLock();
            try {
                callback.alarmComplete(asBinder());
            } catch (Throwable ignored) {
            }
            worker.post(() -> wake(wakeLock, true));
        }
    };

    private ScheduleWakeDaemon(File dir, File logFile) {
        this.dir = dir;
        this.logFile = logFile;
        HandlerThread thread = new HandlerThread("sched-wake");
        thread.start();
        this.worker = new Handler(thread.getLooper());
    }

    @SuppressWarnings("deprecation")
    public static void main(String[] args) {
        String dirArg = null;
        String logArg = null;
        for (String arg : args) {
            if (arg.startsWith("--dir=")) dirArg = arg.substring(6);
            else if (arg.startsWith("--log=")) logArg = arg.substring(6);
        }
        if (dirArg == null || logArg == null) {
            System.err.println("[" + TAG + "] missing args");
            System.exit(2);
            return;
        }
        if (Looper.getMainLooper() == null) {
            Looper.prepareMainLooper();
        }
        ScheduleWakeDaemon daemon = new ScheduleWakeDaemon(new File(dirArg), new File(logArg));
        // 日志轮转后启动时的 stderr 重定向失效，未捕获异常显式写入当前日志文件
        Thread.UncaughtExceptionHandler previous = Thread.getDefaultUncaughtExceptionHandler();
        Thread.setDefaultUncaughtExceptionHandler((thread, tr) -> {
            daemon.logCrash(thread, tr);
            if (previous != null) previous.uncaughtException(thread, tr);
            else Runtime.getRuntime().halt(1);
        });
        if (!daemon.acquireLock()) {
            daemon.log("another daemon holds the lock, exit");
            System.exit(0);
            return;
        }
        daemon.start();
        Looper.loop();
    }

    private boolean acquireLock() {
        try {
            if (!dir.isDirectory() && !dir.mkdirs()) return false;
            lockChannel = FileChannel.open(new File(dir, ScheduleWakePlan.LOCK_FILE).toPath(),
                    StandardOpenOption.CREATE, StandardOpenOption.WRITE);
            lock = lockChannel.tryLock();
            if (lock == null) return false;
            byte[] state = ScheduleWakePlan.lockState(Process.myPid(), BuildConfig.VERSION_CODE)
                    .getBytes(StandardCharsets.UTF_8);
            lockChannel.truncate(0);
            lockChannel.write(ByteBuffer.wrap(state), 0);
            return true;
        } catch (IOException | OverlappingFileLockException e) {
            return false;
        }
    }

    @SuppressWarnings("deprecation")
    private void start() {
        log("start pid=" + Process.myPid() + " version=" + BuildConfig.VERSION_CODE + " sdk=" + Build.VERSION.SDK_INT);
        int mask = FileObserver.CLOSE_WRITE | FileObserver.MOVED_TO | FileObserver.DELETE | FileObserver.MOVED_FROM;
        observer = new FileObserver(dir.getAbsolutePath(), mask) {
            @Override
            public void onEvent(int event, String path) {
                if (!ScheduleWakePlan.PLAN_FILE.equals(path)) return;
                worker.removeCallbacks(planChanged);
                worker.postDelayed(planChanged, RELOAD_DEBOUNCE_MS);
            }
        };
        observer.startWatching();
        worker.post(planChanged);
    }

    // ───────────────── 状态机 ─────────────────

    /**
     * 每次循环都从磁盘重读计划，防止单次触发耗时期间计划已被修改或删除
     * mayWait：闹钟早到时可持锁在进程内等到唤醒点
     */
    private void wake(IBinder heldLock, boolean mayWait) {
        cancelDeferredWake();
        if (recovering) {
            releaseWakeLock(heldLock);
            return;
        }
        IBinder wakeLock = heldLock != null ? heldLock : acquireWakeLock();
        try {
            while (true) {
                String text = readPlanText();
                ScheduleWakePlan loaded = ScheduleWakePlan.parse(text);
                String reason = rejectReason(loaded);
                if (reason != null) {
                    exit(reason);
                    return;
                }
                adopt(text, loaded);
                long now = System.currentTimeMillis();
                for (ScheduleWakePlan.Entry x : loaded.expired(now, handled)) {
                    handled.add(x.key());
                    log(x.key() + " skipped late=" + (now - x.scheduledTimeMs()) + "ms");
                }
                ScheduleWakePlan.Entry e = loaded.firstPending(now, handled);
                if (e == null) {
                    exit("plan exhausted");
                    return;
                }
                if (e.wakeAtMs() > now) {
                    arm(e.wakeAtMs());
                    long early = e.wakeAtMs() - now;
                    // ColorOS 会把闹钟提前几分钟送达，重挂的又被推迟十几分钟；闹钟只作兜底
                    if (mayWait && wakeLock != null && early <= EARLY_WAIT_MAX_MS) {
                        deferWake(wakeLock, early, "alarm early", true);
                        wakeLock = null;
                    }
                    return;
                }
                long settle = ringNotBeforeElapsed - SystemClock.elapsedRealtime();
                if (settle > 0) {
                    // 闹钟兜底深睡，顺带挂上死亡监听
                    arm(now + settle);
                    deferWake(wakeLock, settle, "system_server just restarted", false);
                    wakeLock = null;
                    return;
                }
                // 死讯可能还排在队列后面，敲门失败也会把条目记成已处理
                if (!systemServicesAlive()) {
                    log(e.key() + " deferred: system services gone");
                    enterRecovery();
                    return;
                }
                handled.add(e.key());
                if (ringSafely(loaded, e)) {
                    exit("app requested stop");
                    return;
                }
                mayWait = false;
            }
        } catch (Throwable tr) {
            if (isSystemServerGone(tr)) {
                log("wake failed: " + rootCause(tr) + ", waiting for system services");
                enterRecovery();
            } else {
                exit("wake failed: " + rootCause(tr));
            }
        } finally {
            releaseWakeLock(wakeLock);
        }
    }

    /** 只注册最近一个唤醒点，同一 listener 重复 set 会自动替换旧闹钟 */
    private void arm(long wakeAtMs) throws ReflectiveOperationException, RemoteException {
        com.aliothmoon.maameow.third.wrappers.AlarmManager alarms = ServiceManager.getAlarmManager();
        alarms.set(SHELL_PACKAGE, android.app.AlarmManager.RTC_WAKEUP, wakeAtMs, listener, ALARM_TAG);
        watchSystemServer(alarms.asBinder());
        recoverAttempts = 0;
        log("armed at " + formatTime(wakeAtMs));
    }

    private void deferWake(IBinder wakeLock, long delayMs, String why, boolean mayWait) {
        deferredLock = wakeLock;
        deferredMayWait = mayWait;
        if (wakeLock != null) extendWakeLock(wakeLock, delayMs);
        worker.postDelayed(deferredWake, delayMs);
        log(why + ", waiting " + delayMs + "ms");
    }

    private void cancelDeferredWake() {
        worker.removeCallbacks(deferredWake);
        IBinder lock = deferredLock;
        deferredLock = null;
        releaseWakeLock(lock);
    }

    // ───────────────── system_server 重启 ─────────────────

    /**
     * system_server 重启会带走挂好的闹钟，守护进程却还活着，没人叫醒它
     * 每个 binder 各挂一个监听，迟到的旧死讯不会误伤新挂上的
     */
    private void watchSystemServer(IBinder alarmService) throws RemoteException {
        if (alarmService == watchedAlarmService) return;
        alarmService.linkToDeath(() -> worker.post(() -> {
            if (alarmService == watchedAlarmService) onSystemServerDied();
        }), 0);
        watchedAlarmService = alarmService;
    }

    private void onSystemServerDied() {
        log("system_server died, waiting for system services");
        enterRecovery();
    }

    private void enterRecovery() {
        watchedAlarmService = null;
        recovering = true;
        cancelDeferredWake();
        scheduleRecover();
    }

    private void scheduleRecover() {
        worker.removeCallbacks(recoverTask);
        worker.postDelayed(recoverTask, RECOVER_POLL_MS);
    }

    private void recover() {
        if (++recoverAttempts > RECOVER_MAX_ATTEMPTS) {
            exit("system services not back");
            return;
        }
        if (!systemServicesAlive()) {
            scheduleRecover();
            return;
        }
        ServiceManager.reset();
        recovering = false;
        ringNotBeforeElapsed = SystemClock.elapsedRealtime() + RECOVER_SETTLE_MS;
        wake(null, false);
    }

    private static boolean systemServicesAlive() {
        for (String service : RECOVER_SERVICES) {
            if (!ServiceManager.hasService(service)) return false;
        }
        return true;
    }

    private static boolean isSystemServerGone(Throwable tr) {
        for (Throwable t = tr; t != null; t = t.getCause() == t ? null : t.getCause()) {
            if (t instanceof RemoteException || t instanceof ServiceManager.ServiceUnavailableException) return true;
        }
        return false;
    }

    private static String rejectReason(ScheduleWakePlan loaded) {
        if (loaded == null) return "plan missing or invalid";
        if (loaded.versionCode() != BuildConfig.VERSION_CODE) {
            return "plan version " + loaded.versionCode() + " != " + BuildConfig.VERSION_CODE;
        }
        if (!new File(loaded.apkPath()).exists()) return "apk gone: " + loaded.apkPath();
        return null;
    }

    private void adopt(String text, ScheduleWakePlan loaded) {
        if (!text.equals(lastPlanText)) {
            lastPlanText = text;
            log("plan entries=" + loaded.entries().size());
        }
        Set<String> keys = new HashSet<>();
        for (ScheduleWakePlan.Entry e : loaded.entries()) keys.add(e.key());
        handled.retainAll(keys);
    }

    private String readPlanText() {
        File file = new File(dir, ScheduleWakePlan.PLAN_FILE);
        if (!file.isFile()) return null;
        try {
            return new String(Files.readAllBytes(file.toPath()), StandardCharsets.UTF_8);
        } catch (IOException e) {
            log("read plan failed: " + e);
            return null;
        }
    }

    // ───────────────── 敲门 ─────────────────

    private boolean ringSafely(ScheduleWakePlan p, ScheduleWakePlan.Entry e) {
        try {
            return ring(p, e);
        } catch (Throwable tr) {
            log(e.key() + " ring failed: " + rootCause(tr));
            return false;
        }
    }

    private boolean ring(ScheduleWakePlan p, ScheduleWakePlan.Entry e) {
        long begin = SystemClock.elapsedRealtime();
        String key = e.key();
        long late = System.currentTimeMillis() - e.scheduledTimeMs();
        StringBuilder steps = new StringBuilder("allow=").append(allowWhileIdle(p));
        int first = callTrigger(p, e, VIA_PROVIDER);
        steps.append(" A=").append(resultName(first));
        if (first == RESULT_STOP) {
            log(key + " " + steps);
            return true;
        }
        if (isDelivered(first)) {
            log(key + " done " + steps + " cost=" + (SystemClock.elapsedRealtime() - begin) + "ms late=" + late + "ms");
            return false;
        }
        if (e.silentWhenInUse() && isInUse()) {
            log(key + " skipped_in_use " + steps);
            return false;
        }
        String start = wakeByActivity(p);
        // 首次调用超时加 am start 可能已超过 30 秒临时白名单有效期，重试前续期一次
        steps.append(" B=").append(start).append(" allow2=").append(allowWhileIdle(p));
        int second = callTrigger(p, e, VIA_ACTIVITY);
        steps.append(" A2=").append(resultName(second));
        log(key + (isDelivered(second) ? " done " : " failed ")
                + steps + " cost=" + (SystemClock.elapsedRealtime() - begin) + "ms late=" + late + "ms");
        return second == RESULT_STOP;
    }

    private String wakeByActivity(ScheduleWakePlan p) {
        return runCommand("/system/bin/am", "start", "-W", "--user", Integer.toString(p.userId()),
                "--activity-no-animation", "--activity-exclude-from-recents",
                "-n", PACKAGE_NAME + "/" + ScheduleWakeActivity.class.getName());
    }

    private String allowWhileIdle(ScheduleWakePlan p) {
        return runCommand("/system/bin/cmd", "deviceidle", "tempwhitelist", "-u", Integer.toString(p.userId()),
                "-d", Long.toString(TEMP_ALLOWLIST_MS), PACKAGE_NAME);
    }

    private boolean isInUse() {
        Boolean interactive = ServiceManager.getPowerManager().isScreenOnOrNull(0);
        Boolean locked = ServiceManager.getWindowManager().isKeyguardLocked();
        return Boolean.TRUE.equals(interactive) && Boolean.FALSE.equals(locked);
    }

    // ───────────────── provider ─────────────────

    /** 对冻结进程的同步 Binder 调用可能阻塞，放到独立线程做超时控制 */
    private int callTrigger(ScheduleWakePlan p, ScheduleWakePlan.Entry e, String via) {
        long deadline = System.currentTimeMillis() + PROVIDER_TIMEOUT_MS;
        Future<Integer> future = callExecutor.submit(() -> callTriggerOnce(p, e, via, deadline));
        try {
            return future.get(PROVIDER_TIMEOUT_MS, TimeUnit.MILLISECONDS);
        } catch (TimeoutException te) {
            future.cancel(true);
            return CALL_TIMEOUT;
        } catch (Throwable tr) {
            log(e.key() + " call " + via + " failed: " + rootCause(tr));
            return CALL_ERROR;
        }
    }

    private int callTriggerOnce(ScheduleWakePlan p, ScheduleWakePlan.Entry e, String via, long deadline)
            throws Exception {
        ActivityManager am = ServiceManager.getActivityManager();
        IBinder token = new Binder();
        // OriginOS 冻结态下直接返回 null（PD2046 实测），转走 Activity 解冻路径
        IContentProvider provider = am.getContentProviderExternal(AUTHORITY, p.userId(), token, ALARM_TAG);
        if (provider == null) return CALL_UNAVAILABLE;
        try {
            // 超时取消的线程可能在进程解冻后才拿到 provider，避免继续调用
            if (Thread.currentThread().isInterrupted()) return CALL_TIMEOUT;
            Bundle extras = new Bundle();
            extras.putString(KEY_STRATEGY_ID, e.strategyId());
            extras.putLong(KEY_SCHEDULED_TIME, e.scheduledTimeMs());
            extras.putString(KEY_VIA, via);
            extras.putLong(KEY_DEADLINE, deadline);
            Bundle reply = RootIContentProviderCompat.call(provider, null, null, AUTHORITY, METHOD_TRIGGER,
                    e.key(), extras);
            if (reply == null) return CALL_ERROR;
            String error = reply.getString(KEY_ERROR);
            if (error != null) log(e.key() + " app error via " + via + ": " + error);
            return reply.getInt(KEY_RESULT, CALL_ERROR);
        } finally {
            am.removeContentProviderExternal(AUTHORITY, token, p.userId());
        }
    }

    private static boolean isDelivered(int result) {
        return result == RESULT_CLAIMED || result == RESULT_ALREADY_STARTED;
    }

    private static String resultName(int result) {
        return switch (result) {
            case RESULT_CLAIMED -> "claimed";
            case RESULT_ALREADY_STARTED -> "already_started";
            case RESULT_STOP -> "stop";
            case RESULT_FAILED -> "app_failed";
            case CALL_UNAVAILABLE -> "unavailable";
            case CALL_TIMEOUT -> "timeout";
            default -> "error";
        };
    }

    // ───────────────── 唤醒锁 ─────────────────

    /** 超时释放挂在主线程 Looper 上，防止 worker 阻塞导致锁无法释放 */
    private IBinder acquireWakeLock() {
        IBinder token = new Binder();
        try {
            ServiceManager.getPowerManager().acquireWakeLock(token, android.os.PowerManager.PARTIAL_WAKE_LOCK,
                    ALARM_TAG, SHELL_PACKAGE);
        } catch (Throwable tr) {
            log("acquire wake lock failed: " + rootCause(tr));
            return null;
        }
        main.postDelayed(() -> releaseWakeLock(token), token, WAKE_LOCK_CAP_MS);
        return token;
    }

    private void extendWakeLock(IBinder token, long ms) {
        main.removeCallbacksAndMessages(token);
        main.postDelayed(() -> releaseWakeLock(token), token, ms + WAKE_LOCK_CAP_MS);
    }

    private void releaseWakeLock(IBinder token) {
        if (token == null) return;
        main.removeCallbacksAndMessages(token);
        try {
            ServiceManager.getPowerManager().releaseWakeLock(token);
        } catch (Throwable ignored) {
        }
    }

    // ───────────────── 杂项 ─────────────────

    /** am start 失败时退出码仍为 0，有输出时一并附上以便排查 */
    private String runCommand(String... cmd) {
        java.lang.Process proc = null;
        try {
            proc = new ProcessBuilder(cmd)
                    .redirectErrorStream(true)
                    .redirectInput(ProcessBuilder.Redirect.from(DEV_NULL))
                    .start();
            if (!proc.waitFor(COMMAND_TIMEOUT_MS, TimeUnit.MILLISECONDS)) return "timeout";
            String out = readOutput(proc.getInputStream());
            int code = proc.exitValue();
            return out.isEmpty() ? Integer.toString(code) : code + "[" + out + "]";
        } catch (Throwable tr) {
            return "error[" + rootCause(tr) + "]";
        } finally {
            if (proc != null) {
                if (proc.isAlive()) proc.destroyForcibly();
                try {
                    proc.getInputStream().close();
                } catch (IOException ignored) {
                }
            }
        }
    }

    private static String readOutput(InputStream in) throws IOException {
        byte[] buf = new byte[2048];
        int total = 0;
        int n;
        while (total < buf.length && (n = in.read(buf, total, buf.length - total)) > 0) total += n;
        return new String(buf, 0, total, StandardCharsets.UTF_8).trim().replaceAll("\\s*\\n\\s*", " | ");
    }

    /** 先停监听并释放文件锁，避免撤闹钟阻塞期间阻碍新守护进程启动 */
    private void exit(String reason) {
        log("exit: " + reason);
        if (observer != null) observer.stopWatching();
        try {
            if (lockChannel != null) lockChannel.close();
        } catch (IOException ignored) {
        }
        ProcessExit.exit(reason, () -> {
            try {
                ServiceManager.getAlarmManager().remove(listener);
            } catch (Throwable tr) {
                log("cancel alarm failed: " + rootCause(tr));
            }
        });
    }

    private void logCrash(Thread thread, Throwable tr) {
        log("uncaught on " + thread.getName() + ": " + Log.getStackTraceString(tr));
    }

    @SuppressLint("LogNotTimber")
    private synchronized void log(String msg) {
        Log.i(TAG, msg);
        try {
            if (logFile.length() > LOG_MAX_BYTES) {
                File old = new File(logFile.getPath() + ScheduleWakePlan.ROTATED_LOG_SUFFIX);
                //noinspection ResultOfMethodCallIgnored
                old.delete();
                //noinspection ResultOfMethodCallIgnored
                logFile.renameTo(old);
            }
            try (FileOutputStream out = new FileOutputStream(logFile, true)) {
                out.write((logTime.format(new Date()) + " " + msg + "\n").getBytes(StandardCharsets.UTF_8));
            }
        } catch (IOException ignored) {
        }
    }

    private synchronized String formatTime(long epochMs) {
        return logTime.format(new Date(epochMs));
    }

    private static String rootCause(Throwable tr) {
        Throwable t = tr;
        while (t.getCause() != null && t.getCause() != t) t = t.getCause();
        return t.getClass().getSimpleName() + ": " + t.getMessage();
    }
}
