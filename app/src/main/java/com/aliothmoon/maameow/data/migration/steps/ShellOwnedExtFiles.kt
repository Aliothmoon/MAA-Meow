package com.aliothmoon.maameow.data.migration.steps

import com.aliothmoon.maameow.RemoteService
import com.aliothmoon.maameow.data.config.MaaPathConfig
import com.aliothmoon.maameow.data.migration.RemoteMigration
import timber.log.Timber

/**
 * 旧版 MaaCore 跑在提权进程里，往外置 Maa/ 写下的 asst.log、interface/ 等属主是 shell 或 root
 * 不清掉会挡住日志镜像与调试产物对账覆盖它们；按属主判断，来回升降级后也能再清一次
 */
class ShellOwnedExtFiles(private val pathConfig: MaaPathConfig) : RemoteMigration {

    override val id = "shell-owned-ext-files"
    override val removableSince = "0.32.0"

    override suspend fun run(remote: RemoteService) {
        val deleted = remote.purgeLegacyElevatedFiles(pathConfig.rootDir)
        if (deleted > 0) Timber.i("%s: purged %d entries", id, deleted)
    }
}
