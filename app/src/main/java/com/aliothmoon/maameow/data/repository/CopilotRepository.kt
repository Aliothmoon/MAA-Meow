package com.aliothmoon.maameow.data.repository

import com.aliothmoon.maameow.data.migration.LegacyResourcePath
import com.aliothmoon.maameow.data.config.MaaPathConfig
import com.aliothmoon.maameow.data.model.CopilotConfig
import com.aliothmoon.maameow.data.resource.MaaFileSystem
import com.aliothmoon.maameow.data.model.copilot.CopilotListItem
import com.aliothmoon.maameow.utils.JsonUtils
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import timber.log.Timber
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.StandardCopyOption

class CopilotRepository(
    private val pathConfig: MaaPathConfig,
    private val fileSystem: MaaFileSystem,
) {
    companion object {
        private const val TAG = "CopilotRepository"
        private const val COPILOT_DIR = "copilot"
        private const val TASK_LIST_FILE = "task_list.json"
        private const val CONFIG_FILE = "config.json"
    }

    private val externalCopilotDir: File
        get() = File(pathConfig.rootDir, COPILOT_DIR)

    private val copilotDir: File
        get() = externalCopilotDir.also { it.mkdirs() }

    private val internalCopilotDir: File
        get() = File(pathConfig.internalMaaDir, COPILOT_DIR)

    // 输入框逐字保存会并发写同一文件，串成按调用顺序、整文件替换
    private val writeLock = Mutex()

    private fun writeReplacing(dir: File, fileName: String, text: String) {
        ensureDirectory(dir)
        val file = File(dir, fileName)
        val tmp = File(dir, "$fileName.tmp")
        tmp.writeText(text, Charsets.UTF_8)
        try {
            Files.move(tmp.toPath(), file.toPath(), StandardCopyOption.REPLACE_EXISTING)
        } catch (e: IOException) {
            tmp.delete()
            throw e
        }
    }

    private suspend fun writeStateFile(fileName: String, text: String) = writeLock.withLock {
        withContext(Dispatchers.IO) {
            val primary = externalCopilotDir
            val primaryError = try {
                writeReplacing(primary, fileName, text)
                runCatching { File(internalCopilotDir, fileName).delete() }
                return@withContext
            } catch (e: IOException) {
                e
            } catch (e: SecurityException) {
                e
            }
            Timber.w(primaryError, "$TAG: 外置状态文件不可写，回退到内部目录: %s", fileName)
            writeReplacing(internalCopilotDir, fileName, text)
        }
    }

    private fun readStateFile(fileName: String): String? {
        val ext = File(externalCopilotDir, fileName)
        val internal = File(internalCopilotDir, fileName)
        val candidates = if (internal.isFile && (!ext.isFile || internal.lastModified() >= ext.lastModified())) {
            listOf(internal, ext)
        } else {
            listOf(ext, internal)
        }
        var lastError: Throwable? = null
        for (file in candidates) {
            if (!file.isFile) continue
            try {
                return file.readText(Charsets.UTF_8)
            } catch (e: IOException) {
                lastError = e
            } catch (e: SecurityException) {
                lastError = e
            }
        }
        if (lastError != null) throw lastError
        return null
    }

    /**
     * 保存 copilot JSON 到文件
     * @param id 作业 ID (用于文件名)
     * @param json 作业 JSON 内容
     * @return 保存的文件绝对路径
     */
    suspend fun saveCopilotJson(id: Int, json: String): String = withContext(Dispatchers.IO) {
        val savedPath = writeCopilotFile("${id}.json", json)
        Timber.d("$TAG: 作业已保存: $savedPath")
        savedPath
    }

    /**
     * 保存 copilot JSON 到文件 (自定义文件名)
     * @param fileName 文件名 (不含路径)
     * @param json 作业 JSON 内容
     * @return 保存的文件绝对路径
     */
    suspend fun saveCopilotJsonByName(fileName: String, json: String): String =
        withContext(Dispatchers.IO) {
            val nameWithoutExt = fileName.substringBeforeLast(".")
            val ext = fileName.substringAfterLast(".", "json")
            val hash = Integer.toHexString(nameWithoutExt.hashCode()).takeLast(6)
            val safeName = "${nameWithoutExt}_${hash}.${ext}".replace(Regex("[^a-zA-Z0-9._-]"), "_")
            val savedPath = writeCopilotFile(safeName, json)
            Timber.d("$TAG: 作业已保存: $savedPath (原始: $fileName)")
            savedPath
        }

    private fun writeCopilotFile(fileName: String, json: String): String {
        val primary = externalCopilotDir
        val primaryError = try {
            return writeTextEnsuringDir(primary, fileName, json)
        } catch (e: IOException) {
            e
        } catch (e: SecurityException) {
            e
        }
        Timber.w(primaryError, "$TAG: 外置作业目录不可写，回退到内部目录: %s", primary.absolutePath)
        val fallback = internalCopilotDir
        return try {
            writeTextEnsuringDir(fallback, fileName, json)
        } catch (e: IOException) {
            e.addSuppressed(primaryError)
            throw e
        } catch (e: SecurityException) {
            throw IOException("Failed to write copilot file: ${File(fallback, fileName).absolutePath}", e).apply {
                addSuppressed(primaryError)
            }
        }
    }

    private fun ensureDirectory(dir: File) {
        if (!dir.isDirectory && !dir.mkdirs() && !dir.isDirectory) {
            throw IOException("Failed to create copilot directory: ${dir.absolutePath}")
        }
    }

    private fun writeTextEnsuringDir(dir: File, fileName: String, json: String): String {
        ensureDirectory(dir)
        val file = File(dir, fileName)
        file.writeText(json, Charsets.UTF_8)
        return file.absolutePath
    }

    /**
     * 从文件路径读取 copilot JSON
     */
    suspend fun readCopilotJson(filePath: String): String? = withContext(Dispatchers.IO) {
        try {
            fileSystem.readUtf8(filePath)
        } catch (e: Exception) {
            Timber.e(e, "$TAG: 读取作业文件失败: $filePath")
            null
        }
    }

    /**
     * 删除 copilot JSON 文件
     */
    suspend fun deleteCopilotJson(filePath: String): Boolean = withContext(Dispatchers.IO) {
        try {
            if (fileSystem.isReadOnlyPath(filePath)) return@withContext false
            File(filePath).delete()
        } catch (e: Exception) {
            Timber.e(e, "$TAG: 删除作业文件失败: $filePath")
            false
        }
    }

    /**
     * 清空 copilot 目录
     */
    suspend fun clearCopilotDir() = withContext(Dispatchers.IO) {
        listOf(externalCopilotDir, internalCopilotDir).forEach { dir ->
            runCatching {
                if (dir.isDirectory) {
                    dir.listFiles()?.forEach { it.delete() }
                }
            }.onFailure { e ->
                Timber.e(e, "$TAG: 清空 copilot 目录失败: %s", dir.absolutePath)
            }
        }
        Timber.d("$TAG: copilot 目录已清空")
    }

    /**
     * 获取 copilot 目录路径
     */
    fun getCopilotDir(): String = copilotDir.absolutePath

    suspend fun loadTaskList(): List<CopilotListItem> = withContext(Dispatchers.IO) {
        runCatching {
            val content = readStateFile(TASK_LIST_FILE) ?: return@runCatching emptyList()
            val items = JsonUtils.common.decodeFromString<List<CopilotListItem>>(content)
            // 旧版存的外置 Maa/resource/ 作业路径一次性改写为 VFS 路径
            val rewritten = items.map { it.copy(filePath = LegacyResourcePath.rewrite(it.filePath)) }
            if (rewritten != items) saveTaskList(rewritten)
            rewritten
        }.onFailure {
            Timber.e(it, "$TAG: 加载战斗列表失败")
        }.getOrDefault(emptyList())
    }

    suspend fun saveTaskList(items: List<CopilotListItem>) {
        runCatching {
            writeStateFile(TASK_LIST_FILE, JsonUtils.common.encodeToString(items))
        }.onFailure {
            Timber.e(it, "$TAG: 保存战斗列表失败")
        }
    }

    suspend fun loadConfig(): CopilotConfig? = withContext(Dispatchers.IO) {
        runCatching {
            val content = readStateFile(CONFIG_FILE) ?: return@runCatching null
            JsonUtils.common.decodeFromString<CopilotConfig>(content)
        }.onFailure {
            Timber.e(it, "$TAG: 加载自动战斗配置失败")
        }.getOrNull()
    }

    suspend fun saveConfig(config: CopilotConfig) {
        runCatching {
            writeStateFile(CONFIG_FILE, JsonUtils.common.encodeToString(config))
        }.onFailure {
            Timber.e(it, "$TAG: 保存自动战斗配置失败")
        }
    }
}
