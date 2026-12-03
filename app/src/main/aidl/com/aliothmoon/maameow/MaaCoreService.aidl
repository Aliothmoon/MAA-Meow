package com.aliothmoon.maameow;

import com.aliothmoon.maameow.remote.CoreMount;

interface MaaCoreService {

    int pid();

    boolean LoadResource(String path);

    // 回调经 ICoreHost 的事件流送达
    boolean CreateInstance();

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

    boolean SetUserDir(String path);

    boolean mountLayers(in String[] clearPrefixes, in CoreMount[] mounts);

    // 任务参数引用的文件随任务一起挂上
    int AppendTaskWithMounts(String type, String params, in CoreMount[] mounts);
}
