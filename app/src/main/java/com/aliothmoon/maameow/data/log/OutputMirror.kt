package com.aliothmoon.maameow.data.log

import com.aliothmoon.maameow.data.config.MaaPathConfig
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import timber.log.Timber
import java.io.File

/**
 * worker 输出的外置镜像：worker 在跑时每 3 秒合并一次，任务结束、出错取证、导出前调 [flush] 立即刷
 * App 自己读日志的地方（导出、取证）刷完再读，不依赖镜像进度
 */
class OutputMirror(private val pathConfig: MaaPathConfig) {

    private val mutex = Mutex()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private val mirror by lazy {
        LogMirror(pathConfig.outDir, File(pathConfig.debugDir), File(pathConfig.rootDir))
    }

    fun start(workerActive: Flow<Boolean>) {
        scope.launch {
            workerActive.distinctUntilChanged().collectLatest { active ->
                flush()
                while (active) {
                    delay(INTERVAL_MS)
                    flush()
                }
            }
        }
    }

    suspend fun flush() = withContext(Dispatchers.IO) {
        mutex.withLock {
            runCatching { mirror.run() }.onFailure { Timber.w(it, "log mirror failed") }
        }
    }

    private companion object {
        const val INTERVAL_MS = 3_000L
    }
}
