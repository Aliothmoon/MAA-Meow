package com.aliothmoon.maameow.domain.service

import com.aliothmoon.maameow.MaaCoreService
import com.aliothmoon.maameow.domain.models.WorkerExit
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow

/**
 * MaaCore worker 会话：worker 跑在 RemoteService 下，这里负责起停、取调用代理、收回调
 * 每拉起一次 worker，[getOrNull] 返回的对象身份（asBinder）都不同，调用方据此判断 worker 是否换过
 */
interface CoreSession {

    fun interface Callback {
        fun onCallback(msg: Int, json: String)
    }

    data class UnexpectedDeath(val pid: Int, val diedAtMs: Long, val exit: WorkerExit)

    val service: StateFlow<MaaCoreService?>
    val unexpectedDeath: SharedFlow<UnexpectedDeath>

    fun getOrNull(): MaaCoreService?

    /** 输出 fd 被拒收（SELinux）时 worker 改写本地，由 App 拉取镜像 */
    var localOutputs: Boolean

    /** 输出 fd 被拒收时 worker 自身日志环也交不过去，改写提权侧运行目录 */
    fun attachLocalCoreLog()

    /** 当前实例的回调接收者；回调按 seq 送达，漏掉的会补齐 */
    fun setCallback(cb: Callback?)

    /** 立刻按 seq 补齐积压事件，不等定期补拉 */
    suspend fun syncEvents()

    /** 没有活着的 worker 就拉起一个；要求已连上 RemoteService */
    suspend fun ensureConnected(): MaaCoreService

    suspend fun restartProcess()
}
