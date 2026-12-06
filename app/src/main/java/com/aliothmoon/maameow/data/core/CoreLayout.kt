package com.aliothmoon.maameow.data.core

import com.aliothmoon.maameow.domain.service.MaaVfsPaths
import com.aliothmoon.maameow.utils.JsonUtils
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import java.io.File
import java.security.MessageDigest

/** worker 挂载与暂存的纯规则，不碰 Android API */
internal object CoreLayout {

    /**
     * LoadResource 层序（plan §4.3），顺序即覆盖优先级：
     * base → 自定义包名 → 热更 → 全球服 base → 全球服热更 → overrides
     */
    /** globalClient 为全球服客户端名，国服传 null */
    fun layers(
        globalClient: String?,
        hasGamePackage: Boolean,
        hotUpdateFiles: List<String>,
        hasGlobalBase: Boolean,
        hasOverrides: Boolean,
    ): List<String> = buildList {
        add(MaaVfsPaths.BASE_ROOT)
        if (hasGamePackage) add(MaaVfsPaths.GAME_PACKAGE_ROOT)
        if (hotUpdateFiles.isNotEmpty()) add(MaaVfsPaths.HOT_UPDATE_ROOT)
        if (globalClient != null) {
            if (hasGlobalBase) add(MaaVfsPaths.globalRoot(globalClient))
            if (hotUpdateFiles.any { it.startsWith("global/$globalClient/resource/") }) {
                add(MaaVfsPaths.hotUpdateGlobalRoot(globalClient))
            }
        }
        if (hasOverrides) add(MaaVfsPaths.OVERRIDES_ROOT)
    }

    /** root 下全部普通文件的相对路径（/ 分隔，排序） */
    fun listFiles(root: File): List<String> {
        if (!root.isDirectory) return emptyList()
        return root.walkTopDown().filter { it.isFile }.map { it.relativeTo(root).invariantSeparatorsPath }.sorted().toList()
    }

    /** 把 dst 对齐成 src：新增或大小、修改时间变了的复制过去，src 已删的从 dst 删掉；返回对齐后的相对路径 */
    fun mirror(src: File, dst: File): List<String> {
        val files = listFiles(src)
        val keep = files.toSet()
        files.forEach { rel ->
            val from = File(src, rel)
            val to = File(dst, rel)
            if (!to.isFile || to.length() != from.length() || to.lastModified() != from.lastModified()) {
                writeReplacing(to, from.readBytes())
                to.setLastModified(from.lastModified())
            }
        }
        listFiles(dst).filter { it !in keep }.forEach { File(dst, it).delete() }
        if (dst.isDirectory) {
            dst.walkBottomUp().filter { it != dst && it.isDirectory && it.list().isNullOrEmpty() }.forEach { it.delete() }
        }
        return files
    }

    /** 先写临时文件再改名：worker 已打开的 fd 绑定旧文件实体，不会读到写了一半的内容 */
    fun writeReplacing(file: File, bytes: ByteArray) {
        if (file.isFile && file.length() == bytes.size.toLong() && file.readBytes().contentEquals(bytes)) return
        file.parentFile?.mkdirs()
        val tmp = File(file.parentFile, ".${file.name}.tmp")
        tmp.writeBytes(bytes)
        if (!tmp.renameTo(file)) {
            tmp.delete()
            throw IllegalStateException("rename ${tmp.path} -> ${file.path} failed")
        }
    }

    fun gamePackageConfig(base: String, overrides: Map<String, String>): String {
        val config = JsonUtils.common.parseToJsonElement(base).jsonObject
        return JsonObject(
            config + mapOf(
                "packageName" to JsonObject(overrides.mapValues { JsonPrimitive(it.value) }),
                "connection" to JsonArray(emptyList()),
            )
        ).toString()
    }

    class StagedTask(val params: String, val files: Map<String, File>)

    /**
     * 任务参数里引用的真实文件（作业、自定义基建等）按内容哈希暂存进 stageRoot，路径改写成 /maa_vfs 虚拟路径
     * copilot_list 一个任务可引用多个文件，运行中还会逐个重读，所以全部暂存、按内容寻址
     */
    fun stageTaskFiles(type: String, params: String, stageRoot: File): StagedTask {
        val root = runCatching { JsonUtils.common.parseToJsonElement(params) }.getOrNull()
            ?: return StagedTask(params, emptyMap())
        val bucket = bucketOf(type)
        val files = LinkedHashMap<String, File>()
        val rewritten = rewrite(root) { path ->
            val src = File(path)
            val bytes = src.readBytes()
            val hash = sha256(bytes).take(16)
            val staged = File(stageRoot, "$bucket/$hash/${src.name}")
            if (!staged.isFile) writeReplacing(staged, bytes)
            MaaVfsPaths.stagedFile(bucket, hash, src.name).also { files[it] = staged }
        }
        return if (files.isEmpty()) StagedTask(params, emptyMap()) else StagedTask(rewritten.toString(), files)
    }

    val TASK_BUCKETS = listOf("copilot", "custom_infrast", "files")

    private fun bucketOf(type: String): String = when {
        type.contains("Copilot") || type == "VideoRecognition" -> TASK_BUCKETS[0]
        type == "Infrast" -> TASK_BUCKETS[1]
        else -> TASK_BUCKETS[2]
    }

    private fun rewrite(e: JsonElement, stage: (String) -> String): JsonElement = when (e) {
        is JsonObject -> JsonObject(e.mapValues { rewrite(it.value, stage) })
        is JsonArray -> JsonArray(e.map { rewrite(it, stage) })
        is JsonPrimitive -> {
            val s = if (e.isString) e.content else null
            if (s != null && !MaaVfsPaths.isVfsPath(s) && File(s).let { it.isAbsolute && it.isFile }) JsonPrimitive(stage(s)) else e
        }
    }

    private fun sha256(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
}
