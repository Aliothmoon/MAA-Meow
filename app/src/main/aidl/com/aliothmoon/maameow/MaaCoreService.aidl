package com.aliothmoon.maameow;

import android.app.Notification;
import android.os.IBinder;
import com.aliothmoon.maameow.MaaCoreCallback;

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

    boolean enterForeground(int notificationId, in Notification notification);

    void exitForeground();
}
