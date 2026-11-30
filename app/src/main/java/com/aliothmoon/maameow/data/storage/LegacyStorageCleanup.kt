package com.aliothmoon.maameow.data.storage

import android.content.Context
import com.aliothmoon.maameow.constant.MaaFiles
import com.aliothmoon.maameow.data.config.MaaPathConfig
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import timber.log.Timber
import java.io.File

/**
 * 升级到纯零落盘 .pak 架构后的一次性旧目录清理（释放 261–522 MB）
 *
 * 用户目录（copilot/、custom_infrast/、overrides/、operbox/、debug/）原地保留不动，
 * 仅删除已废弃的 Android/data/.../Maa/resource/、cache/resource/、last_resource_update.zip、.version
 */
class LegacyStorageCleanup(
    private val context: Context,
    private val pathConfig: MaaPathConfig,
) {
    private val markerFile: File
        get() = File(pathConfig.internalMaaDir, ".legacy_cleaned_v1")

    suspend fun cleanupExternalResourcesIfNeeded() = withContext(Dispatchers.IO) {
        if (markerFile.isFile) return@withContext
        // 同时清理旧的 ResourceInitDiagnostics 内部报告文件
        runCatching { File(context.filesDir, "resource_init_diag.txt").delete() }

        val extBase = context.getExternalFilesDir(null) ?: return@withContext
        val extRoot = File(extBase, MaaFiles.MAA)
        var allDeleted = true
        if (extRoot.isDirectory) {
            val targets = listOf(
                File(extRoot, MaaFiles.RESOURCE),
                // 只删旧 maa.plus 缓存，cache/avatars 是 MaaCore 的头像缓存，要保留
                File(extRoot, "${MaaFiles.CACHE}/${MaaFiles.RESOURCE}"),
                File(extRoot, MaaFiles.LAST_RESOURCE_UPDATE_ZIP),
                File(extRoot, MaaFiles.APP_VERSION_FILE),
            )
            var deletedAny = false
            for (t in targets) {
                if (t.exists()) {
                    val ok = runCatching { t.deleteRecursively() }.getOrDefault(false)
                    Timber.i("LegacyStorageCleanup: delete %s -> %s", t.absolutePath, ok)
                    if (ok) deletedAny = true else allDeleted = false
                }
            }
            if (deletedAny) {
                Timber.i("LegacyStorageCleanup: reclaimed legacy external resource storage")
            }
        }
        if (allDeleted) {
            runCatching {
                markerFile.parentFile?.mkdirs()
                markerFile.writeText("1")
            }
        }
    }

}
