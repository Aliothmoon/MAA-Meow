package com.aliothmoon.maameow.remote.recovery

import com.aliothmoon.maameow.BuildConfig
import java.io.File

/** 独立于 CoreDataDir.ROOT，避免被清除核心数据误删 */
object RecoveryPaths {
    const val LEGACY_SCREEN_FLAG_PATH = "/data/local/tmp/maa_screen_flag"
    private const val BASE_APPLICATION_ID = "com.aliothmoon.maameow"
    private const val SOCKET_PREFIX = "maameow.recovery."

    fun recoveryDir(applicationId: String = BuildConfig.APPLICATION_ID): File {
        val dirName = if (applicationId == BASE_APPLICATION_ID) {
            "maameow_recovery"
        } else {
            val suffix = applicationId.removePrefix("$BASE_APPLICATION_ID.").replace('.', '_')
            "maameow_recovery_$suffix"
        }
        return File("/data/local/tmp", dirName)
    }

    fun journalFile(
        userId: Int,
        applicationId: String = BuildConfig.APPLICATION_ID,
    ): File {
        val name = if (userId <= 0) "journal.json" else "journal_u$userId.json"
        return File(recoveryDir(applicationId), name)
    }

    fun legacyAudioMigratedMarker(
        userId: Int,
        applicationId: String = BuildConfig.APPLICATION_ID,
    ): File {
        val name = if (userId <= 0) "audio_v1.migrated" else "audio_v1_u$userId.migrated"
        return File(recoveryDir(applicationId), name)
    }

    fun leaseSocketName(
        userId: Int,
        applicationId: String = BuildConfig.APPLICATION_ID,
    ): String = if (userId <= 0) {
        "$SOCKET_PREFIX$applicationId"
    } else {
        "$SOCKET_PREFIX$applicationId.u$userId"
    }

    fun fallbackLockFileFor(journalFile: File): File =
        File(journalFile.parentFile ?: File("."), "${journalFile.nameWithoutExtension}.lock")

    fun hasLegacyScreenFlag(applicationId: String = BuildConfig.APPLICATION_ID): Boolean =
        applicationId == BASE_APPLICATION_ID
}
