package com.aliothmoon.maameow;

import android.app.Notification;
import android.os.IBinder;
import com.aliothmoon.maameow.MaaCoreCallback;
import com.aliothmoon.maameow.remote.CoreMount;

interface MaaCoreService {

    oneway void destroy();

    boolean initCoreEnv(
        String overlayPackPath,
        String userDir,
        IBinder mainProcessToken,
        IBinder remoteServiceBinder
    );

    void rebindRemoteService(IBinder remoteServiceBinder);

    int pid();

    boolean LoadResource(String path);

    boolean CreateInstance(MaaCoreCallback callback);

    void DestroyInstance();

    boolean hasInstance();

    boolean SetInstanceOption(int key, String value);

    int AsyncConnect(String path, String address, String config, boolean block);

    void SetConnectionExtras(String name, String extras);

    boolean Connected();

    int AppendTask(String type, String params);

    boolean SetTaskParams(int taskId, String params);

    int[] GetTasksList();

    boolean Start();

    boolean Stop();

    boolean Running();

    String GetVersion();

    oneway void setLogMinPriority(int priority);

    oneway void setLogTzOffsetSeconds(int offsetSec);

    // :maacore 专用，worker 实现返回 false（T8 随 :maacore 删除）
    boolean enterForeground(int notificationId, in Notification notification);

    void exitForeground();

    // worker 专用，:maacore 实现返回 false；worker 的回调经 ICoreHost 事件流，CreateInstance 的 callback 参数忽略
    boolean SetUserDir(String path);

    boolean mountLayers(in String[] clearPrefixes, in CoreMount[] mounts);

    // 任务参数引用的文件随任务一起挂上
    int AppendTaskWithMounts(String type, String params, in CoreMount[] mounts);
}
