# 只锁按名查找的入口

-keepattributes SourceFile,LineNumberTable
-renamesourcefileattribute SourceFile
-keepattributes Signature,InnerClasses,EnclosingMethod,*Annotation*

# JNI RegisterNatives & native callbacks
-keep class com.aliothmoon.maameow.bridge.NativeBridgeLib {
    native <methods>;
    private static void onShmChanged(int, int);
    private static void onShmDetached(int);
}
-keep class com.aliothmoon.maameow.bridge.WorkerHostLib {
    native <methods>;
    private static void onEvent(int, byte[]);
    private static boolean onTouch(int, int, int, int, int);
    private static boolean onKey(int, int, int);
    private static boolean onStartApp(java.lang.String, int, boolean);
    private static void onWorkerExit(int, boolean, int, int, byte[]);
    private static void onDebugChanged();
}
-keep class com.aliothmoon.maameow.vfs.NativeVfsLib {
    native <methods>;
}
-keep class com.aliothmoon.maameow.utils.log.NativeLogLib {
    native <methods>;
}

# Shizuku / Root 按类名拉起
-keep class com.aliothmoon.maameow.remote.RemoteServiceImpl { <init>(); }
-keep class com.aliothmoon.maameow.root.RemoteServiceStarter {
    public static void main(java.lang.String[]);
}
-keep class com.aliothmoon.maameow.remote.recovery.RecoveryRunner {
    public static void main(java.lang.String[]);
}
# 定时唤醒守护进程（app_process 入口与系统隐藏闹钟回调接口）
-keep class com.aliothmoon.maameow.root.ScheduleWakeDaemon {
    public static void main(java.lang.String[]);
}
-keepclassmembers class * extends android.app.IAlarmListener$Stub {
    public void doAlarm(android.app.IAlarmCompleteListener);
}
-keep class com.aliothmoon.maameow.root.RootUserService { *; }
-keep class com.aliothmoon.maameow.root.RemoteLogBootstrap { *; }
-keep class com.aliothmoon.maameow.root.RootServiceBootstrapProvider { *; }

# AIDL
-keep class com.aliothmoon.maameow.RemoteService { *; }
-keep class com.aliothmoon.maameow.RemoteService$Stub { *; }
-keep class com.aliothmoon.maameow.MaaCoreService { *; }
-keep class com.aliothmoon.maameow.MaaCoreService$Stub { *; }
-keep class com.aliothmoon.maameow.ICoreHost { *; }
-keep class com.aliothmoon.maameow.ICoreHost$Stub { *; }
-keep class com.aliothmoon.maameow.ICoreEventCallback { *; }
-keep class com.aliothmoon.maameow.ICoreEventCallback$Stub { *; }
-keep class com.aliothmoon.maameow.ITouchEventCallback { *; }
-keep class com.aliothmoon.maameow.ITouchEventCallback$Stub { *; }
-keep class com.aliothmoon.maameow.remote.PermissionGrantRequest { *; }
-keep class com.aliothmoon.maameow.remote.PermissionStateInfo { *; }
-keep class com.aliothmoon.maameow.remote.CoreEvent { *; }
-keep class com.aliothmoon.maameow.remote.CoreMount { *; }
-keep class com.aliothmoon.maameow.remote.DebugEntry { *; }

-keepclasseswithmembernames class * {
    native <methods>;
}

# SMTP：ServiceLoader / mailcap 点名的实现，imap/pop3 缺一个就炸
-keep class org.eclipse.angus.mail.smtp.** { *; }
-keep class org.eclipse.angus.mail.imap.** { *; }
-keep class org.eclipse.angus.mail.pop3.** { *; }
-keep class org.eclipse.angus.mail.handlers.** { *; }
-keep class org.eclipse.angus.mail.util.MailStreamProvider { *; }
-keep class org.eclipse.angus.activation.*RegistryProviderImpl { *; }
-dontwarn org.eclipse.angus.**
-dontwarn jakarta.**
-dontwarn javax.**

# 任务覆盖编辑器：Gson 解 language-configuration；OnigRegExp 依赖 joni 静态初始化
-keep class org.eclipse.tm4e.** { *; }
-keep class io.github.rosemoe.sora.langs.textmate.** { *; }
-keep class org.joni.** { *; }
-keep class org.jcodings.** { *; }
-dontwarn org.eclipse.jdt.annotation.**
-dontwarn org.joni.**
-dontwarn org.jcodings.**

# FakeContext / ShellContentResolver：acquireProvider 等对编译期不可见，R8 当死代码删掉
-keep class com.aliothmoon.maameow.third.FakeContext { *; }
-keep class com.aliothmoon.maameow.third.FakeContext$* { *; }
-keepclassmembers class * extends android.content.ContentResolver {
    *** acquireProvider(...);
    *** acquireUnstableProvider(...);
    *** releaseProvider(...);
    *** releaseUnstableProvider(...);
    *** unstableProviderDied(...);
}

# xzakota 焦点/超级岛模板靠 kotlinx.serialization 反射字段
-keep class com.xzakota.hyper.notification.** { *; }

# 落盘 Enum.name / valueOf
-keepclassmembers enum com.aliothmoon.maameow.** {
    <fields>;
    public static **[] values();
    public static ** valueOf(java.lang.String);
}
