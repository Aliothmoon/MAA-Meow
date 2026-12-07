package com.aliothmoon.maameow;

import android.os.ParcelFileDescriptor;
import com.aliothmoon.maameow.ICoreEventCallback;
import com.aliothmoon.maameow.MaaCoreService;
import com.aliothmoon.maameow.remote.CoreEvent;
import com.aliothmoon.maameow.remote.DebugEntry;

// RemoteService 托管的 MaaCore worker：起停、调用代理、带 seq 的事件流
interface ICoreHost {
    // 已在运行时返回现有 pid，失败返回 -1
    int startWorker();

    // 最近一次 startWorker 失败的详情 JSON：error，等到退出时另有 signaled / value / reason；上次成功为 null
    @nullable String lastStartFailure();

    void stopWorker();

    int workerPid();

    MaaCoreService core();

    // 回调与 worker 退出记录都经这里，seq 跨 worker 重启单调递增
    void setEventCallback(ICoreEventCallback callback);

    long lastEventSeq();

    List<CoreEvent> eventsSince(long seq);

    // worker 本地调试产物清单；顺带执行本地总量上限
    List<DebugEntry> listDebug();

    // 把 path 的内容灌进 sink 后关闭；立即返回、后台写管道，调用方随即关掉自己手里的写端
    // 0 已开始写，1 文件已不存在，-1 路径非法
    int pullDebugFile(String path, in ParcelFileDescriptor sink);
    // 输出 fd 被拒收时 worker 写本地的日志（debug/asst.log、debug/asst.bak.log、crash.log）
    // 从 offset 起灌到打开时的末尾；返回打开时的长度，-1 名字非法，-2 不存在
    long pullOutput(String name, long offset, in ParcelFileDescriptor sink);

    // 输出 fd 被拒收时 worker 自身日志环改写提权侧运行目录，导出经 readRuntimeLogTail 读
    void attachLocalCoreLog();
}
