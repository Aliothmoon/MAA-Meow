package com.aliothmoon.maameow;

import com.aliothmoon.maameow.remote.CoreEvent;

oneway interface ICoreEventCallback {
    void onEvent(in CoreEvent event);

    // worker 本地调试产物有变化（已合并 0.5 秒），App 据此对账拉取
    void onDebugChanged();
}
