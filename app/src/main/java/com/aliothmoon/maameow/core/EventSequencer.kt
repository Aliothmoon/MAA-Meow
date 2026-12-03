package com.aliothmoon.maameow.core

import com.aliothmoon.maameow.remote.CoreEvent

/**
 * worker 事件按 seq 顺序送达：跳号时先按页补齐缺口，补不上这条先不送，留给补齐循环按顺序一起取
 * [deliver] 在 [lock] 内调用；调用方用同一把锁护着自己的状态（worker 退出记录与发布新 worker 要互斥）
 * [fetch] 取 seq 之后的一页，失败返回 null
 */
internal class EventSequencer(private val lock: Any, private val deliver: (CoreEvent) -> Unit) {

    private var lastSeq = 0L

    fun last(): Long = synchronized(lock) { lastSeq }

    /** 换绑 RemoteService 时从对方当前的 seq 接着收，之前的不补 */
    fun resetTo(seq: Long) = synchronized(lock) { lastSeq = seq }

    fun onEvent(event: CoreEvent, fetch: (Long) -> List<CoreEvent>?) {
        if (event.seq > last() + 1 && !catchUp(event.seq, fetch)) return
        synchronized(lock) { deliverLocked(event) }
    }

    /** 按页补齐 seq < [before] 的事件；拉取失败返回 false，lastSeq 停在缺口前；环里已丢掉的跳过 */
    fun catchUp(before: Long, fetch: (Long) -> List<CoreEvent>?): Boolean {
        while (true) {
            val since = last()
            if (since >= before - 1) return true
            val page = fetch(since) ?: return false
            if (page.isEmpty()) return true
            synchronized(lock) { page.filter { it.seq < before }.forEach(::deliverLocked) }
            // 对方回了不前进的页也不能原地打转
            if (page.last().seq >= before - 1 || last() == since) return true
        }
    }

    private fun deliverLocked(event: CoreEvent) {
        if (event.seq <= lastSeq) return
        lastSeq = event.seq
        deliver(event)
    }
}
