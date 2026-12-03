package com.aliothmoon.maameow.data.migration.steps

import android.content.Context
import com.aliothmoon.maameow.constant.MaaFiles
import com.aliothmoon.maameow.data.migration.AppMigration
import timber.log.Timber
import java.io.File

/**
 * 解压式资源时代留在外置 Maa/ 下的资源副本（261–522 MB）
 * 用户数据（copilot/、custom_infrast/、overrides/、operbox/、debug/、cache/avatars）不动
 */
class ExtExtractedResources(private val context: Context) : AppMigration {

    override val id = "ext-extracted-resources"
    override val removableSince = "0.32.0"

    private fun targets(): List<File> {
        val legacyDiag = File(context.filesDir, "resource_init_diag.txt")
        val extRoot = context.getExternalFilesDir(null)?.let { File(it, MaaFiles.MAA) } ?: return listOf(legacyDiag)
        return listOf(
            legacyDiag,
            File(extRoot, MaaFiles.RESOURCE),
            File(extRoot, "${MaaFiles.CACHE}/${MaaFiles.RESOURCE}"),
            File(extRoot, MaaFiles.LAST_RESOURCE_UPDATE_ZIP),
            File(extRoot, MaaFiles.APP_VERSION_FILE),
        )
    }

    override suspend fun isNeeded() = targets().any { it.exists() }

    override suspend fun run() {
        targets().filter { it.exists() }.forEach {
            Timber.i("%s: delete %s -> %s", id, it.absolutePath, it.deleteRecursively())
        }
    }
}
