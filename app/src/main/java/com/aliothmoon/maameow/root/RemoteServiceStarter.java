package com.aliothmoon.maameow.root;

import android.os.Binder;
import android.os.IBinder;
import android.os.Looper;
import android.os.Parcel;
import android.os.ParcelFileDescriptor;

import com.aliothmoon.maameow.constant.LogConfig;
import com.aliothmoon.maameow.remote.RemoteRuntimePaths;
import com.aliothmoon.maameow.third.Ln;
import com.aliothmoon.maameow.utils.log.LogCatalog;

import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.TimeZone;

/** Shizuku / Root 共用的提权服务入口 */
public final class RemoteServiceStarter {

    private static final String TAG = "RemoteServiceStarter";
    private static final int DESTROY_TRANSACTION_CODE = 16777115;

    // linkToDeath 随 BinderProxy 被 GC 而失效，须持强引用保证死亡通知可送达
    private static IBinder appLifecycleBinder;
    private static IBinder.DeathRecipient appDeathRecipient;

    private RemoteServiceStarter() {
    }

    // app_process 进程没有系统建好的主 Looper，只能自己建
    @SuppressWarnings("deprecation")
    public static void main(String[] args) {
        Ln.setEarlyBootStderr(true);
        System.err.println("[" + TAG + "] main() entry");
        if (Looper.getMainLooper() == null) {
            Looper.prepareMainLooper();
        }

        RootUserService.CreatedService createdService = RootUserService.create(args);
        if (createdService == null) {
            System.err.println("[" + TAG + "] service creation returned null");
            System.exit(1);
            return;
        }
        System.err.println("[" + TAG + "] service created, token=" + createdService.token());

        if (!sendBinder(createdService)) {
            System.err.println("[" + TAG + "] sendBinder() failed");
            System.exit(1);
            return;
        }
        System.err.println("[" + TAG + "] sendBinder() ok, entering Looper");

        Looper.loop();
        System.exit(0);
    }

    private static boolean sendBinder(RootUserService.CreatedService createdService) {
        RootServiceBootstrapClient.BootstrapResult result = RootServiceBootstrapClient.attachRemoteService(
                createdService.packageName(),
                createdService.userId(),
                createdService.token(),
                createdService.service()
        );
        if (result == null) {
            return false;
        }

        IBinder service = createdService.service();
        try {
            IBinder.DeathRecipient recipient = () -> onAppGone("app binder died", service);
            IBinder lifecycleBinder = result.lifecycleBinder();
            lifecycleBinder.linkToDeath(recipient, 0);
            appLifecycleBinder = lifecycleBinder;
            appDeathRecipient = recipient;
        } catch (Throwable tr) {
            Ln.e(TAG + ": failed to link app lifecycle binder", tr);
            return false;
        }
        attachRemoteLogRing(result, createdService.serviceClassLoader());
        watchLifeline(result.lifeline(), service);
        return true;
    }

    /** 两路死讯先到先走：binder 通知要等线程池，被卡住的调用占满时送不到，lifeline 独占线程不受影响 */
    private static void onAppGone(String reason, IBinder service) {
        ProcessExit.exit(reason, () -> destroyService(service));
    }

    private static void attachRemoteLogRing(
            RootServiceBootstrapClient.BootstrapResult result,
            ClassLoader serviceClassLoader
    ) {
        ArrayList<ParcelFileDescriptor> logFds = result.logFds();
        long maxSegmentBytes = result.logMaxSegmentBytes();
        int minPriority = result.logMinPriority();
        int tzOffsetSec = result.logTzOffsetSec();
        if (result.logFdsRejected()) {
            // App 给的外置文件 fd 被拒收：日志环改写提权侧运行目录，导出经 readRuntimeLogTail 读
            logFds = openLocalLogRing();
            maxSegmentBytes = LogConfig.REMOTE_LOG_SEGMENT_BYTES;
            tzOffsetSec = TimeZone.getDefault().getOffset(System.currentTimeMillis()) / 1000;
        }
        if (logFds == null || logFds.isEmpty()) {
            clampRemoteLogMinPriority(serviceClassLoader);
            return;
        }
        boolean attached = false;
        try {
            int[] rawFds = new int[logFds.size()];
            for (int i = 0; i < logFds.size(); i++) {
                ParcelFileDescriptor pfd = logFds.get(i);
                rawFds[i] = pfd != null ? pfd.getFd() : -1;
            }
            Class<?> bridge = serviceClassLoader.loadClass(RemoteLogBootstrap.class.getName());
            Method attach = bridge.getMethod("attachFdRing", int[].class, long.class, int.class, int.class);
            if (Boolean.TRUE.equals(attach.invoke(
                    null,
                    rawFds,
                    maxSegmentBytes,
                    minPriority,
                    tzOffsetSec
            ))) {
                attached = true;
                Method isHooked = bridge.getMethod("isLiblogHooked");
                if (Boolean.TRUE.equals(isHooked.invoke(null))) {
                    Ln.setEarlyBootStderr(false);
                    Ln.setNativeLogActive(true);
                }
            }
        } catch (Throwable tr) {
            Ln.w(TAG + ": attachRemoteLogRing failed", tr);
        } finally {
            if (!attached) {
                clampRemoteLogMinPriority(serviceClassLoader);
            }
            for (ParcelFileDescriptor pfd : logFds) {
                if (pfd != null) {
                    try {
                        pfd.close();
                    } catch (IOException ignored) {
                    }
                }
            }
        }
    }

    private static ArrayList<ParcelFileDescriptor> openLocalLogRing() {
        try {
            File dir = new File(RemoteRuntimePaths.INSTANCE.getRUNTIME_DIR());
            ArrayList<ParcelFileDescriptor> fds = LogCatalog.INSTANCE.getREMOTE().openAppend(dir);
            Ln.w(TAG + ": log fds rejected, remote log ring falls back to " + dir);
            return fds;
        } catch (Throwable tr) {
            Ln.w(TAG + ": open local log ring failed", tr);
            return null;
        }
    }

    private static void clampRemoteLogMinPriority(ClassLoader serviceClassLoader) {
        if (serviceClassLoader == null) return;
        try {
            Class<?> bridge = serviceClassLoader.loadClass(RemoteLogBootstrap.class.getName());
            Method clamp = bridge.getMethod("clampMinPriorityWarn");
            clamp.invoke(null);
        } catch (Throwable ignored) {
        }
    }

    private static void watchLifeline(ParcelFileDescriptor lifeline, IBinder service) {
        if (lifeline == null) {
            Ln.w(TAG + ": no lifeline, relying on binder death only");
            return;
        }
        Thread watcher = new Thread(() -> {
            try (InputStream in = new ParcelFileDescriptor.AutoCloseInputStream(lifeline)) {
                // App 从不写，阻塞到它退出、内核关掉写端时的 EOF
                while (in.read() >= 0) {
                }
            } catch (IOException e) {
                Ln.w(TAG + ": lifeline read failed, relying on binder death only", e);
                return;
            }
            onAppGone("app lifeline closed", service);
        }, "app-lifeline");
        watcher.setDaemon(true);
        watcher.start();
    }

    private static void destroyService(IBinder service) {
        if (service == null || !service.pingBinder()) {
            return;
        }

        Parcel data = Parcel.obtain();
        Parcel reply = Parcel.obtain();
        try {
            String descriptor = service.getInterfaceDescriptor();
            if (descriptor != null) {
                data.writeInterfaceToken(descriptor);
            }
            service.transact(DESTROY_TRANSACTION_CODE, data, reply, Binder.FLAG_ONEWAY);
        } catch (Throwable tr) {
            Ln.w(TAG + ": destroy remote service failed", tr);
        } finally {
            data.recycle();
            reply.recycle();
        }
    }
}
