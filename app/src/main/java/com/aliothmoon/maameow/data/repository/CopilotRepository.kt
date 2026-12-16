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

    private val internalCopilotDir: File
        get() = File(pathConfig.internalMaaDir, COPILOT_DIR)

    // 同名文件共用 .tmp，写入全部串行；输入框逐字保存也靠它保序
    private val writeLock = Mutex()

    private fun writeReplacing(dir: File, fileName: String, text: String): File {
        if (!dir.isDirectory && !dir.mkdirs() && !dir.isDirectory) {
            throw IOException("Failed to create copilot directory: ${dir.absolutePath}")
        }
        val file = File(dir, fileName)
        val tmp = File(dir, "$fileName.tmp")
        try {
            tmp.writeText(text, Charsets.UTF_8)
            Files.move(tmp.toPath(), file.toPath(), StandardCopyOption.REPLACE_EXISTING)
        } catch (e: IOException) {
            tmp.delete()
            throw e
        }
        return file
    }

    /** 外置优先，不可写时回退内部；[dropInternal] 时外置写成功即删内部旧副本 */
    private suspend fun writeWithFallback(fileName: String, text: String, dropInternal: Boolean = false): File =
        writeLock.withLock {
            withContext(Dispatchers.IO) {
                val primaryError = try {
                    val file = writeReplacing(externalCopilotDir, fileName, text)
                    if (dropInternal) File(internalCopilotDir, fileName).delete()
                    return@withContext file
                } catch (e: IOException) {
                    e
                } catch (e: SecurityException) {
                    e
                }
                Timber.w("$TAG: 外置不可写，回退内部目录: %s (%s)", fileName, primaryError)
                try {
                    writeReplacing(internalCopilotDir, fileName, text)
                } catch (e: IOException) {
                    throw e.apply { addSuppressed(primaryError) }
                } catch (e: SecurityException) {
                    throw IOException("Failed to write copilot file: $fileName", e).apply { addSuppressed(primaryError) }
                }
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
    suspend fun saveCopilotJson(id: Int, json: String): String {
        val savedPath = writeWithFallback("${id}.json", json).absolutePath
        Timber.d("$TAG: 作业已保存: $savedPath")
        return savedPath
    }

    /**
     * 保存 copilot JSON 到文件 (自定义文件名)
     * @param fileName 文件名 (不含路径)
     * @param json 作业 JSON 内容
     * @return 保存的文件绝对路径
     */
    suspend fun saveCopilotJsonByName(fileName: String, json: String): String {
        val nameWithoutExt = fileName.substringBeforeLast(".")
        val ext = fileName.substringAfterLast(".", "json")
        val hash = Integer.toHexString(nameWithoutExt.hashCode()).takeLast(6)
        val safeName = "${nameWithoutExt}_${hash}.${ext}".replace(Regex("[^a-zA-Z0-9._-]"), "_")
        val savedPath = writeWithFallback(safeName, json).absolutePath
        Timber.d("$TAG: 作业已保存: $savedPath (原始: $fileName)")
        return savedPath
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
            writeWithFallback(TASK_LIST_FILE, JsonUtils.common.encodeToString(items), dropInternal = true)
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
            writeWithFallback(CONFIG_FILE, JsonUtils.common.encodeToString(config), dropInternal = true)
        }.onFailure {
            Timber.e(it, "$TAG: 保存自动战斗配置失败")
        }
    }
}
