package com.aliothmoon.maameow.domain.service

import kotlinx.coroutines.flow.StateFlow
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/** maa.plus 热更读侧；落盘走 [CoreFilesGate] 同一把锁，[awaitFresh] 只能在锁外调 */
interface HotUpdateGate {

    /** 只随 :maacore 会加载的 resource/ 提交递增，gui/ 等界面数据不计 */
    val coreRevision: StateFlow<Int>

    /** 超时不取消请求，先用磁盘上的 */
    suspend fun awaitFresh(clientType: String, budget: Duration = AWAIT_BUDGET)

    companion object {
        val AWAIT_BUDGET = 5.seconds

        /** 预加载只是提速，超时照旧加载，任务启动时还会按 [AWAIT_BUDGET] 再等 */
        val PRELOAD_BUDGET = 2.seconds
    }
}
