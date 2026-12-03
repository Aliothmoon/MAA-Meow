package com.aliothmoon.maameow.data.migration

import com.aliothmoon.maameow.RemoteService

/**
 * 升级兼容：每项按条件触发、可重复执行，能扛来回升降级
 * 业务代码不感知；到 [removableSince]（发版后 2 个小版本）整块删除，UpgradeMigrationsTest 到期提醒
 */
sealed interface UpgradeMigration {
    val id: String
    val removableSince: String
}

/** App 进程自己能做的，启动时执行 */
interface AppMigration : UpgradeMigration {
    suspend fun isNeeded(): Boolean
    suspend fun run()
}

/** 要提权侧动手的（shell / root 属主的文件），每次连上 RemoteService 执行，条件判断在提权侧 */
interface RemoteMigration : UpgradeMigration {
    suspend fun run(remote: RemoteService)
}
