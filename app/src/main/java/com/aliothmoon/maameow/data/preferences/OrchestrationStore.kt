package com.aliothmoon.maameow.data.preferences

import android.content.Context
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json
import timber.log.Timber
import java.io.File
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.UUID

@Serializable
data class OrchestrationStep(
    val id: String = UUID.randomUUID().toString(),
    val profileId: String,
)

/** 一条编排：按顺序执行的配置档列表 */
@Serializable
data class Orchestration(
    val id: String = UUID.randomUUID().toString(),
    val name: String,
    val steps: List<OrchestrationStep> = emptyList(),
)

class OrchestrationStore(private val context: Context) {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO.limitedParallelism(1))
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }
    private val file = File(context.filesDir, "orchestrations.json")
    private val mutex = Mutex()

    private val _orchestrations = MutableStateFlow<List<Orchestration>>(emptyList())
    val orchestrations: StateFlow<List<Orchestration>> = _orchestrations.asStateFlow()

    private val _isLoaded = MutableStateFlow(false)
    val isLoaded: StateFlow<Boolean> = _isLoaded.asStateFlow()

    init {
        scope.launch {
            mutex.withLock {
                _orchestrations.value = runCatching {
                    if (file.exists()) {
                        json.decodeFromString(ListSerializer(Orchestration.serializer()), file.readText())
                    } else {
                        emptyList()
                    }
                }.getOrElse {
                    Timber.w(it, "OrchestrationStore: load failed")
                    emptyList()
                }
                _isLoaded.value = true
            }
        }
    }

    fun create(name: String) {
        val trimmed = name.trim()
        if (trimmed.isEmpty()) return
        mutate { list -> list + Orchestration(name = trimmed) }
    }

    fun rename(id: String, name: String) {
        val trimmed = name.trim()
        if (trimmed.isEmpty()) return
        mutate { list -> list.map { if (it.id == id) it.copy(name = trimmed) else it } }
    }

    fun delete(id: String) {
        mutate { list -> list.filterNot { it.id == id } }
    }

    fun addStep(orchestrationId: String, profileId: String) {
        mutate { list ->
            list.map {
                if (it.id == orchestrationId) it.copy(steps = it.steps + OrchestrationStep(profileId = profileId)) else it
            }
        }
    }

    fun removeStep(orchestrationId: String, stepId: String) {
        mutate { list ->
            list.map {
                if (it.id == orchestrationId) it.copy(steps = it.steps.filterNot { s -> s.id == stepId }) else it
            }
        }
    }

    fun moveStep(orchestrationId: String, stepId: String, delta: Int) {
        mutate { list ->
            list.map {
                if (it.id != orchestrationId) return@map it
                val index = it.steps.indexOfFirst { s -> s.id == stepId }
                val target = index + delta
                if (index < 0 || target !in it.steps.indices) return@map it
                val mutable = it.steps.toMutableList()
                val tmp = mutable[index]
                mutable[index] = mutable[target]
                mutable[target] = tmp
                it.copy(steps = mutable)
            }
        }
    }

    /** 配置备份恢复：整表替换并落盘，旧备份没有该字段时调用方不调用 */
    suspend fun importOrchestrations(orchestrations: List<Orchestration>) {
        isLoaded.first { it }
        mutex.withLock {
            _orchestrations.value = orchestrations
            persistLocked()
        }
    }

    private fun mutate(block: (List<Orchestration>) -> List<Orchestration>) {
        scope.launch {
            mutex.withLock {
                _orchestrations.value = block(_orchestrations.value)
                persistLocked()
            }
        }
    }

    private fun persistLocked() {
        runCatching {
            val text = json.encodeToString(ListSerializer(Orchestration.serializer()), _orchestrations.value)
            val tmp = File(context.filesDir, "orchestrations.json.tmp")
            tmp.writeText(text)
            try {
                Files.move(
                    tmp.toPath(),
                    file.toPath(),
                    StandardCopyOption.REPLACE_EXISTING,
                    StandardCopyOption.ATOMIC_MOVE,
                )
            } catch (e: AtomicMoveNotSupportedException) {
                // 个别文件系统不支持原子 rename：退化为覆盖式 move，旧文件在新内容写成功后才会被替换
                Files.move(tmp.toPath(), file.toPath(), StandardCopyOption.REPLACE_EXISTING)
            }
        }.onFailure { Timber.w(it, "OrchestrationStore: persist failed") }
    }
}
