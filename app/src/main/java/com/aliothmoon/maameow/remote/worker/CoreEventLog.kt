package com.aliothmoon.maameow.remote.worker

import com.aliothmoon.maameow.maa.AsstMsg
import com.aliothmoon.maameow.remote.CoreEvent

/**
 * worker 事件环：seq 在 RemoteService 进程内单调递增、跨 worker 重启不回退
 * 超出容量先丢普通回调，终态与 worker 退出记录留到最后，App 冻结后仍能用 eventsSince 补到终态
 */
internal class CoreEventLog(private val capacity: Int = 256) {
    private val events = ArrayDeque<CoreEvent>()
    private var lastSeq = 0L

    @Synchronized
    fun append(msg: Int, json: String): CoreEvent {
        val event = CoreEvent(++lastSeq, msg, json)
        events.addLast(event)
        while (events.size > capacity) {
            val index = events.indexOfFirst { !isSticky(it.msg) }
            if (index >= 0) events.removeAt(index) else events.removeFirst()
        }
        return event
    }

    @Synchronized
    fun since(seq: Long): List<CoreEvent> = events.filter { it.seq > seq }

    @Synchronized
    fun lastSeq(): Long = lastSeq

    companion object {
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
