package com.aliothmoon.maameow;

import android.content.Intent;
import android.os.ParcelFileDescriptor;
import android.view.Surface;
import com.aliothmoon.maameow.IBridgeShmCallback;
import com.aliothmoon.maameow.ICoreHost;
import com.aliothmoon.maameow.ITouchEventCallback;
import com.aliothmoon.maameow.remote.PermissionGrantRequest;
import com.aliothmoon.maameow.remote.PermissionStateInfo;
import com.aliothmoon.maameow.remote.ProcessExitRecord;
import com.aliothmoon.maameow.remote.VirtualDisplayStatus;
import com.aliothmoon.maameow.remote.WakeOutcome;

interface RemoteService {

    oneway void destroy() = 16777114; // Destroy method defined by Shizuku server

    void exit() = 1; // Exit method defined by user

    String version() = 2;

    void test(in Map<String,String> map) = 3;

    void screencap(int width, int height) = 4;

    boolean setForcedDisplaySize(int width, int height) = 6;

    boolean clearForcedDisplaySize() = 7;

    void setup() = 10;

    PermissionStateInfo grantPermissions(in PermissionGrantRequest request) = 11;

    // 主线程不等远端，同一 binder 上的 oneway 按序送达
    oneway void setMonitorSurface(in Surface surface) = 12;

    boolean setVirtualDisplayMode(int mode) = 13;

    int startVirtualDisplay() = 14;

    void stopVirtualDisplay() = 15;

    // contact: 手指 id 0..15，与 MotionEvent pointer id 一致
    oneway void touchDown(int x, int y, int contact) = 17;

    oneway void touchMove(int x, int y, int contact) = 18;

    oneway void touchUp(int x, int y, int contact) = 19;

    // 整体取消当前手势，预览退出时仍按着的手指由远端释放
    oneway void touchCancel() = 42;

    // 后台模式游戏实时帧率，未监控返回 -1
    float getGameFps() = 43;

    // 同步返回远端实际结果，oneway 时失败了 App 还当已熄屏
    boolean setDisplayPower(boolean on) = 20;

    boolean setPlayAudioOpAllowed(String packageName, boolean isAllowed) = 21;

    int pid() = 22;

    int isAppAlive(String packageName) = 23;

    void setVirtualDisplayResolution(int width, int height, int dpi) = 25;

    oneway void setTouchCallback(ITouchEventCallback callback) = 26;

    boolean isPackageInstalled(String packageName) = 28;

    boolean isAppOnVirtualDisplay(String packageName) = 29;

    oneway void setForceFullscreenOnVirtualDisplay(boolean enabled) = 30;

    // 调试用：抓取当前帧缓冲，编码为 PNG 写入 App 传入的 ParcelFileDescriptor
    boolean captureFramePngToFd(in ParcelFileDescriptor fd) = 31;

    // 把漂移到其它 display 的应用任务拉回虚拟显示器，成功返回 true
    boolean moveAppToVirtualDisplay(String packageName) = 32;

    int lockAndSleep() = 34;

    // 设置页自测：先锁屏息屏再解锁；type 为 UnlockCredential.TYPE_*
    int testUnlock(String type, String payload) = 35;

    oneway void startGestureRecord(int timeoutMs) = 36;

    String pollGestureRecord() = 37;

    oneway void cancelGestureRecord() = 38;

    // HyperOS 发岛时短断 com.xiaomi.xmsf 网络
    boolean setPackageNetworkingEnabled(String packageName, boolean enabled) = 41;

    // 当前帧编码为 JPEG 直接回传，无帧或失败返回 null；外部通知附图用
    byte[] captureFrameJpeg(int quality) = 51;

    boolean isSmartResolutionEnabled() = 52;

    // 替被杀的上一个提权进程翻系统日志
    String dumpSystemLog(long sinceMs, long untilMs, int pid, String processPrefix) = 53;

    // 最近一次唤醒解锁（含自测）的步骤与耗时，不含 PIN 与轨迹
    // sinceElapsedMs 为 App 发起解锁时的 elapsedRealtime，更早开始的返回空串
    String getLastWakeTrace(long sinceElapsedMs) = 55;

    // 系统记下的进程退出（含被杀、崩溃），只返回不早于 sinceMs 的；查别的包靠 shell 自带的 DUMP 权限
    List<ProcessExitRecord> getProcessExitRecords(String packageName, long sinceMs, int maxNum) = 56;

    // 卡死诊断用，不能加锁
    String dumpThreads() = 59;

    // 强停游戏，与关虚拟屏分开：前台模式也能真正关掉
    void forceStopGame(String packageName) = 60;

    // 不跑任务单独拉起游戏，后台模式需先建好虚拟屏
    boolean launchGame(String packageName) = 61;

    // 只在任务期间开，否则共用主屏组时主屏无法息屏
    void setUserActivityKeepAlive(boolean enabled) = 62;

    List<String> getVisiblePackages(int displayId) = 63;

    // 解锁后接着拉起并确认界面，一次做完，免得主进程在返回点被冻结；type 为 null 只拉界面
    WakeOutcome wakeAndLaunch(String type, String payload, in Intent launchIntent) = 64;

    // mode 见 VirtualDisplayBackendMode；虚拟屏还在时拒绝切换
    boolean setVirtualDisplayBackend(int mode) = 65;

    VirtualDisplayStatus getVirtualDisplayStatus() = 66;

    // 仅后台 OWN_FOCUS 生效时可用；injectText 返回 TextInjectResult
    int injectText(String text) = 67;

    boolean sendKey(int keyCode, int metaState) = 68;

    // ---- :maacore 跨进程桥接（通道 1：只读 SHM + linkToDeath；通道 2：统一同步控制面）----
    void attachBridgeSession(IBinder clientToken, IBridgeShmCallback shmCallback) = 69;

    void detachBridgeSession(IBinder clientToken) = 70;

    boolean dispatchTouch(int action, int x, int y, int contact, int displayId) = 71;

    boolean dispatchKey(int action, int keyCode, int displayId) = 72;

    boolean startGameOnDisplay(String packageName, int displayId, boolean forceStop) = 73;

    void setStaleFrameGuardActive(boolean active) = 74;

    String readRuntimeLogTail(String fileName, int maxBytes) = 75;

    // 删掉旧版提权进程在 App 外置目录写下的 shell/root 属主文件，返回删除数
    int purgeLegacyElevatedFiles(String appRootDir) = 76;

    oneway void setLogMinPriority(int priority) = 77;

    String dumpCrashLog(int deadPid, String processName, long sinceMs) = 78;

    String dumpAvcDenied(String packageName, in int[] pids) = 79;

    oneway void setLogTzOffsetSeconds(int offsetSec) = 80;

    oneway void setPreviewMinIntervalMs(int intervalMs) = 81;

    boolean ensureLatestFrame() = 82;

    ICoreHost getCoreHost() = 83;
}
