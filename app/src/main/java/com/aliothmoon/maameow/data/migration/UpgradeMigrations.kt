package com.aliothmoon.maameow.data.migration

import android.content.Context
import com.aliothmoon.maameow.RemoteService
import com.aliothmoon.maameow.data.config.MaaPathConfig
import com.aliothmoon.maameow.data.migration.steps.ExtExtractedResources
import com.aliothmoon.maameow.data.migration.steps.LegacyLocalTmpRoot
import com.aliothmoon.maameow.data.migration.steps.ShellOwnedExtFiles
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import timber.log.Timber

/** 全部升级迁移的登记与执行入口 */
class UpgradeMigrations(context: Context, pathConfig: MaaPathConfig) {

    val all: List<UpgradeMigration> = listOf(
        ExtExtractedResources(context),
        LegacyLocalTmpRoot(),
        ShellOwnedExtFiles(pathConfig),
    )

    private val remoteMutex = Mutex()
    private val remoteDone = HashSet<String>()

    suspend fun runAppMigrations() = withContext(Dispatchers.IO) {
        all.filterIsInstance<AppMigration>().forEach { m ->
            runCatching { if (m.isNeeded()) m.run() }
                .onFailure { Timber.w(it, "migration %s failed", m.id) }
        }
    }

    /** 每个进程每项成功一次就够；失败的下次连上再试 */
    suspend fun onRemoteConnected(remote: RemoteService) = withContext(Dispatchers.IO) {
        remoteMutex.withLock {
            all.filterIsInstance<RemoteMigration>().filter { it.id !in remoteDone }.forEach { m ->
                runCatching { m.run(remote) }
                    .onSuccess { remoteDone += m.id }
                    .onFailure { Timber.w(it, "migration %s failed", m.id) }
            }
        }
    }
}
