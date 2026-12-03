package com.aliothmoon.maameow;

import com.aliothmoon.maameow.ICoreEventCallback;
import com.aliothmoon.maameow.MaaCoreService;
import com.aliothmoon.maameow.remote.CoreEvent;

// RemoteService 托管的 MaaCore worker：起停、调用代理、带 seq 的事件流
interface ICoreHost {
    // 已在运行时返回现有 pid，失败返回 -1
    int startWorker();

    void stopWorker();

    int workerPid();

    MaaCoreService core();

    // 回调与 worker 退出记录都经这里，seq 跨 worker 重启单调递增
    void setEventCallback(ICoreEventCallback callback);

    long lastEventSeq();

    List<CoreEvent> eventsSince(long seq);
}
