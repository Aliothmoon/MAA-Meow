package com.aliothmoon.maameow;

import com.aliothmoon.maameow.remote.CoreEvent;

oneway interface ICoreEventCallback {
    void onEvent(in CoreEvent event);
}
