package com.aliothmoon.maameow.remote.internal

import com.aliothmoon.maameow.third.Ln

internal object RemoteLabFlags {
    private const val TAG = "RemoteLabFlags"

    @Volatile
    private var enabled: Set<String> = emptySet()

    fun update(ids: Collection<String>) {
        val next = ids.toSet()
        if (enabled == next) return
        enabled = next
        Ln.i("$TAG: active=${if (next.isEmpty()) "none" else next.sorted().joinToString(",")}")
    }

    fun isEnabled(id: String): Boolean = id in enabled
}
