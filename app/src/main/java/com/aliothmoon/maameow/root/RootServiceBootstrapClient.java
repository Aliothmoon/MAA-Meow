package com.aliothmoon.maameow.root;

import android.content.IContentProvider;
import android.os.Binder;
import android.os.Build;
import android.os.Bundle;
import android.os.IBinder;
import android.os.ParcelFileDescriptor;
import android.util.Log;

import java.util.ArrayList;

import com.aliothmoon.maameow.third.Ln;
import com.aliothmoon.maameow.third.wrappers.ServiceManager;

public final class RootServiceBootstrapClient {

    private RootServiceBootstrapClient() {
    }

    public static BootstrapResult attachRemoteService(String packageName, int userId, String token, IBinder serviceBinder) {
        String authority = packageName + RootServiceBootstrapRegistry.AUTHORITY_SUFFIX;
        IBinder providerToken = new Binder();
        IContentProvider provider = null;
        boolean shouldAck = false;

        System.err.println("[BootstrapClient] attachRemoteService authority=" + authority + " userId=" + userId);
        try {
            provider = ServiceManager.getActivityManager()
                    .getContentProviderExternal(authority, userId, providerToken, authority);
            if (provider == null) {
                Ln.e("Root bootstrap provider is null: " + authority + " user=" + userId);
                System.err.println("[BootstrapClient] getContentProviderExternal returned null");
                return null;
            }
            if (!provider.asBinder().pingBinder()) {
                Ln.e("Root bootstrap provider is dead: " + authority + " user=" + userId);
                System.err.println("[BootstrapClient] provider binder is dead");
                return null;
            }
            System.err.println("[BootstrapClient] provider ok, calling METHOD_ATTACH_REMOTE_SERVICE");

            Bundle extras = new Bundle();
            extras.putString(RootServiceBootstrapRegistry.KEY_TOKEN, token);
            extras.putBinder(RootServiceBootstrapRegistry.KEY_SERVICE_BINDER, serviceBinder);

            Bundle reply = RootIContentProviderCompat.call(
                    provider,
                    null,
                    null,
                    authority,
                    RootServiceBootstrapRegistry.METHOD_ATTACH_REMOTE_SERVICE,
                    null,
                    extras
            );
            if (reply == null) {
                Ln.e("Root bootstrap provider returned null");
                System.err.println("[BootstrapClient] provider.call() returned null");
                return null;
            }
            shouldAck = true;

            IBinder lifecycleBinder = reply.getBinder(RootServiceBootstrapRegistry.KEY_APP_BINDER);
            if (lifecycleBinder == null || !lifecycleBinder.pingBinder()) {
                Ln.e("Root bootstrap app lifecycle binder missing");
                System.err.println("[BootstrapClient] app lifecycle binder missing or dead");
                return null;
            }
            ParcelFileDescriptor lifeline = readLifeline(reply);

            // 日志 fd 被 SELinux 拒收只丢日志环，不影响交接
            ArrayList<ParcelFileDescriptor> logFds = null;
            long logMaxSegmentBytes = 0L;
            int logMinPriority = Log.WARN;
            int logTzOffsetSec = 0;
            boolean logFdsRejected = false;
            try {
                Bundle logReply = RootIContentProviderCompat.call(
                        provider,
                        null,
                        null,
                        authority,
                        RootServiceBootstrapRegistry.METHOD_FETCH_LOG_FDS,
                        token,
                        null
                );
                if (logReply != null) {
                    logFds = readLogFds(logReply);
                    logMaxSegmentBytes = logReply.getLong(RootServiceBootstrapRegistry.KEY_LOG_MAX_SEGMENT_BYTES, 0L);
                    logMinPriority = logReply.getInt(RootServiceBootstrapRegistry.KEY_LOG_MIN_PRIORITY, Log.WARN);
                    logTzOffsetSec = logReply.getInt(RootServiceBootstrapRegistry.KEY_LOG_TZ_OFFSET_SEC, 0);
                }
            } catch (Throwable tr) {
                logFdsRejected = true;
                Ln.w("Root bootstrap log fds rejected", tr);
            }
            System.err.println("[BootstrapClient] lifecycle binder received ok, lifeline=" + (lifeline != null)
                    + ", logFds=" + (logFds != null ? logFds.size() : 0) + ", logFdsRejected=" + logFdsRejected);
            return new BootstrapResult(lifecycleBinder, lifeline, logFds, logMaxSegmentBytes, logMinPriority,
                    logTzOffsetSec, logFdsRejected);
        } catch (Throwable tr) {
            Ln.e("Failed to send binder back to app", tr);
            System.err.println("[BootstrapClient] exception: " + tr);
            tr.printStackTrace(System.err);
            return null;
        } finally {
            if (provider != null) {
                if (shouldAck) {
                    try {
                        RootIContentProviderCompat.call(
                                provider,
                                null,
                                null,
                                authority,
                                RootServiceBootstrapRegistry.METHOD_ACK_BOOTSTRAP,
                                token,
                                null
                        );
                    } catch (Throwable ignored) {
                    }
                }
                ServiceManager.getActivityManager().removeContentProviderExternal(authority, providerToken);
            }
        }
    }

    @SuppressWarnings("deprecation")
    private static ParcelFileDescriptor readLifeline(Bundle reply) {
        try {
            return Build.VERSION.SDK_INT >= 33
                    ? reply.getParcelable(RootServiceBootstrapRegistry.KEY_LIFELINE, ParcelFileDescriptor.class)
                    : reply.getParcelable(RootServiceBootstrapRegistry.KEY_LIFELINE);
        } catch (Throwable tr) {
            // 读不到只少一道防线，binder 死亡通知仍在
            Ln.w("Root bootstrap lifeline unreadable", tr);
            return null;
        }
    }

    @SuppressWarnings("deprecation")
    private static ArrayList<ParcelFileDescriptor> readLogFds(Bundle reply) {
        try {
            return Build.VERSION.SDK_INT >= 33
                    ? reply.getParcelableArrayList(RootServiceBootstrapRegistry.KEY_LOG_FDS, ParcelFileDescriptor.class)
                    : reply.getParcelableArrayList(RootServiceBootstrapRegistry.KEY_LOG_FDS);
        } catch (Throwable tr) {
            Ln.w("Root bootstrap log fds unreadable", tr);
            return null;
        }
    }

    public record BootstrapResult(
            IBinder lifecycleBinder,
            ParcelFileDescriptor lifeline,
            ArrayList<ParcelFileDescriptor> logFds,
            long logMaxSegmentBytes,
            int logMinPriority,
            int logTzOffsetSec,
            boolean logFdsRejected
    ) {
    }
}
