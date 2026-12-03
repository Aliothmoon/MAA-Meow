package com.aliothmoon.maameow.remote.worker

import com.aliothmoon.maameow.maa.AsstMsg
import com.aliothmoon.maameow.remote.CoreEvent

/**
 * worker 事件环：seq 在 RemoteService 进程内单调递增、跨 worker 重启不回退
 * 超出容量先丢普通回调，终态与 worker 退出记录留到最后，App 冻结后仍能用 eventsSince 补到终态
 */
internal class CoreEventLog {
    private val events = ArrayDeque<CoreEvent>()
    private var lastSeq = 0L

    @Synchronized
    fun append(msg: Int, json: String): CoreEvent {
        val event = CoreEvent(++lastSeq, msg, json)
        events.addLast(event)
        while (events.size > CAPACITY) {
            val index = events.indexOfFirst { !isSticky(it.msg) }
            if (index >= 0) events.removeAt(index) else events.removeFirst()
        }
        return event
    }

    /** 按 seq 顺序取一页，至少一条；冻结久了积压的大 JSON 一次回传会超出 binder 上限，调用方循环取完 */
    @Synchronized
    fun since(seq: Long): List<CoreEvent> {
        val page = ArrayList<CoreEvent>()
        var bytes = 0L
        for (event in events) {
            if (event.seq <= seq) continue
            // Parcel 按 UTF-16 写字符串
            bytes += event.json.length * 2L + EVENT_OVERHEAD_BYTES
            if (page.isNotEmpty() && bytes > PAGE_BYTES) break
            page += event
        }
        return page
    }

    @Synchronized
    fun lastSeq(): Long = lastSeq

    companion object {
        const val CAPACITY = 256
        const val PAGE_BYTES = 256 * 1024L
        private const val EVENT_OVERHEAD_BYTES = 32

        private val TERMINAL = intArrayOf(
            AsstMsg.AllTasksCompleted.value,
            AsstMsg.TaskChainStopped.value,
            AsstMsg.Destroyed.value,
            AsstMsg.InitFailed.value,
        )

        fun isTerminal(msg: Int): Boolean = msg in TERMINAL

        private fun isSticky(msg: Int): Boolean = isTerminal(msg) || msg == CoreEvent.WORKER_EXITED
    }
}
