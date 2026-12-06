package com.aliothmoon.maameow.core

import com.aliothmoon.maameow.data.config.MaaPathConfig
import com.aliothmoon.maameow.data.log.DebugReconcile
import com.aliothmoon.maameow.data.log.LocalOutputMirror
import com.aliothmoon.maameow.data.log.LogMirror
import com.aliothmoon.maameow.manager.RemoteServiceManager
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import timber.log.Timber
import java.io.File

/**
 * worker 输出到外置的同步：
 * - 日志：worker 或提权进程在跑时每 3 秒合并镜像一次
 * - 调试产物：RemoteService 提示有变化时按清单对账拉取；提示是 oneway，冻结期间丢了也有每分钟一次的兜底对账
 * 任务出错取证、导出前调 [flush] 两样都立即刷
 */
class OutputMirror(
    private val pathConfig: MaaPathConfig,
    private val coreWorker: CoreWorkerManager,
) {

    private val logMutex = Mutex()
    private val debugMutex = Mutex()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private var local: LocalOutputMirror? = null
    private var localStarts = 0

    private val logs by lazy {
        LogMirror(pathConfig.outDir, File(pathConfig.debugDir))
    }

    fun start() {
        scope.launch {
            combine(coreWorker.service, RemoteServiceManager.state) { core, remote ->
                core != null || remote is RemoteServiceManager.ServiceState.Connected
            }.distinctUntilChanged().collectLatest { active ->
                flush()
                var ticks = 0
                while (active) {
                    delay(INTERVAL_MS)
                    mirrorLogs()
                    if (++ticks % DEBUG_SYNC_TICKS == 0) syncDebug()
                }
            }
        }
        scope.launch {
            coreWorker.debugChanged.conflate().collect { syncDebug() }
        }
        scope.launch {
            // 提权进程还在时 worker 退了要立刻拉：下次起 worker 会清掉本地 crash.log
            coreWorker.service.drop(1).filter { it == null }.collect { mirrorLogs() }
        }
    }

    suspend fun flush() {
        mirrorLogs()
        syncDebug()
    }

    private suspend fun mirrorLogs() = withContext(Dispatchers.IO) {
        logMutex.withLock {
            runCatching {
                // 两种镜像都写外置 asst.log，同时跑槽位镜像会把旧槽内容重抄回去
                if (coreWorker.localOutputs) {
                    mirrorLocalOutputs()
                } else {
                    local = null
                    logs.run()
                }
            }.onFailure { Timber.w(it, "log mirror failed") }
        }
    }

    /** 切到本地输出时从头建 */
    private fun mirrorLocalOutputs() {
        val starts = coreWorker.workerStarts
        val m = local ?: LocalOutputMirror(File(pathConfig.debugDir), File(pathConfig.rootDir)) { name, offset, dest ->
            coreWorker.pullOutput(name, offset, dest)
        }.also {
            local = it
            localStarts = starts
        }
        // 新 worker 的 crash.log 可能不比旧进度短，靠长度认不出重建
        if (starts != localStarts) {
            localStarts = starts
            m.onWorkerRestarted()
        }
        m.run()
    }

    private suspend fun syncDebug() = withContext(Dispatchers.IO) {
        debugMutex.withLock {
            runCatching {
                val remote = coreWorker.listDebug() ?: return@runCatching
                val root = File(pathConfig.debugDir)
                val plan = DebugReconcile.plan(remote, root)
                plan.delete.forEach { File(root, it).delete() }
                var failed = 0
                plan.pull.forEach { if (coreWorker.pullDebug(it, File(root, it.path)) == false) failed++ }
                if (plan.pull.isNotEmpty() || plan.delete.isNotEmpty()) {
                    Timber.d("debug sync: pulled %d, deleted %d, failed %d", plan.pull.size - failed, plan.delete.size, failed)
                }
            }.onFailure { Timber.w(it, "debug sync failed") }
        }
    }

    private companion object {
        const val INTERVAL_MS = 3_000L
        const val DEBUG_SYNC_TICKS = 20
    }
}
