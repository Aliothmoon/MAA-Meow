package com.aliothmoon.maameow.remote.internal

import android.app.AppOpsManager
import com.aliothmoon.maameow.remote.recovery.AudioMuteKind
import com.aliothmoon.maameow.remote.recovery.AudioMuteRecord
import com.aliothmoon.maameow.remote.recovery.RecoveryJournalStore
import com.aliothmoon.maameow.third.Ln
import java.io.File

internal interface AudioAppOpsPort {
    fun check(packageName: String, uid: Int): Int?
    fun mute(packageName: String, uid: Int): AppOpsHelper.PlayAudioMuteResult
    fun restore(
        packageName: String,
        uid: Int,
        originalMode: Int,
        uidModeWritten: Boolean,
    ): Boolean
}

internal interface PlayerVolumePort {
    fun engage(uid: Int): Boolean
    fun restoreVolume(uid: Int): Boolean
}

internal interface AudioJournalPort {
    fun recordsFor(packageName: String): List<AudioMuteRecord>
    fun allRecords(): List<AudioMuteRecord>
    fun put(record: AudioMuteRecord): Boolean
    fun remove(packageName: String, uid: Int): Boolean
}

/** 仅旧版无日志升级首次放行兜底 */
internal interface LegacyMigrationGate {
    fun isMigrated(): Boolean
    fun markMigrated()
}

internal class FileLegacyMigrationGate(private val markerProvider: () -> File?) : LegacyMigrationGate {
    @Volatile
    private var cachedMigrated = false

    override fun isMigrated(): Boolean {
        if (cachedMigrated) return true
        val file = markerProvider() ?: return true
        if (file.exists()) {
            cachedMigrated = true
            return true
        }
        return false
    }

    fun resetCache() {
        cachedMigrated = false
    }

    override fun markMigrated() {
        cachedMigrated = true
        val file = markerProvider() ?: return
        runCatching {
            file.parentFile?.mkdirs()
            if (!file.exists()) file.createNewFile()
        }.onFailure {
            Ln.w("GameAudioMute: failed to write legacy migration marker ${file.absolutePath}: ${it.message}")
        }
    }
}

internal class GameAudioMuteEngine(
    private val appOps: AudioAppOpsPort,
    private val players: PlayerVolumePort,
    private val uidResolver: (String) -> AppUidResult,
    private val journal: AudioJournalPort,
    private val migrationGate: LegacyMigrationGate = AlwaysMigratedGate,
) {
    @Synchronized
    fun setMuted(packageName: String, muted: Boolean): Boolean =
        if (muted) mute(packageName) else unmute(packageName)

    @Synchronized
    fun restoreAll(): Boolean {
        var allOk = true
        for (record in journal.allRecords()) {
            if (!restoreRecord(record, sameBoot = true)) {
                allOk = false
            }
        }
        return allOk
    }

    @Synchronized
    fun restoreRecord(record: AudioMuteRecord, sameBoot: Boolean): Boolean {
        val targetUid = when (val lookup = uidResolver(record.packageName)) {
            is AppUidResult.Found -> lookup.uid
            AppUidResult.NotInstalled -> {
                Ln.i("$TAG: ${record.packageName} not installed, dropping mute record")
                journal.remove(record.packageName, record.uid)
                return true
            }

            is AppUidResult.Error -> {
                // 瞬态异常不当成已卸载，沿用记录 uid 重试
                Ln.w("$TAG: uid lookup error for ${record.packageName}, retrying with saved uid=${record.uid}")
                record.uid
            }
        }

        return when (record.kind) {
            AudioMuteKind.PLAYERS -> {
                val volumeOk = if (sameBoot) {
                    players.restoreVolume(record.uid)
                } else {
                    Ln.i("$TAG: skip cross-reboot player volume restore for ${record.packageName}")
                    true
                }
                val appOpsOk = if (record.needsAppOpsRestore) {
                    appOps.restore(
                        packageName = record.packageName,
                        uid = targetUid,
                        originalMode = record.originalMode,
                        uidModeWritten = record.uidModeWritten,
                    )
                } else {
                    true
                }
                if (!volumeOk || !appOpsOk) {
                    Ln.w(
                        "$TAG: player fallback restore incomplete for ${record.packageName} " +
                            "(volumeOk=$volumeOk appOpsOk=$appOpsOk), record kept"
                    )
                    return false
                }
                journal.remove(record.packageName, record.uid)
                true
            }

            AudioMuteKind.APPOPS -> {
                val ok = appOps.restore(
                    packageName = record.packageName,
                    uid = targetUid,
                    originalMode = record.originalMode,
                    uidModeWritten = record.uidModeWritten,
                )
                if (ok) {
                    journal.remove(record.packageName, record.uid)
                    Ln.i("$TAG: restored ${record.packageName}")
                } else {
                    Ln.w("$TAG: restore ${record.packageName} failed, record kept")
                }
                ok
            }
        }
    }

    private fun mute(pkg: String): Boolean {
        val uid = when (val lookup = uidResolver(pkg)) {
            is AppUidResult.Found -> lookup.uid
            else -> {
                Ln.w("$TAG: mute $pkg failed - cannot resolve uid ($lookup)")
                return false
            }
        }

        migrationGate.markMigrated()

        // 先查记录，防二次静音覆盖原值或误判为外部静音
        val existing = journal.recordsFor(pkg).firstOrNull { it.uid == uid }
        if (existing != null) {
            return reassertExisting(existing)
        }

        val current = appOps.check(pkg, uid)
        if (current != null && AppOpsHelper.isPlayAudioMuted(current)) {
            Ln.i("$TAG: $pkg already muted externally (mode=$current), preserving")
            return true
        }

        val originalMode = current?.takeIf(AppOpsHelper::isPlayAudioAudible)
            ?: AppOpsManager.MODE_ALLOWED
        val appOpsRecord = AudioMuteRecord(
            packageName = pkg,
            uid = uid,
            kind = AudioMuteKind.APPOPS,
            originalMode = originalMode,
            uidModeWritten = false,
            needsAppOpsRestore = true,
        )
        if (!journal.put(appOpsRecord)) {
            Ln.w("$TAG: persist mute record failed for $pkg, aborting mute")
            return false
        }

        val muteResult = appOps.mute(pkg, uid)
        if (muteResult.muted) {
            if (muteResult.uidModeWritten) {
                journal.put(appOpsRecord.copy(uidModeWritten = true))
            }
            Ln.i("$TAG: muted $pkg via appops (uid=$uid, uidMode=${muteResult.uidModeWritten})")
            return true
        }

        Ln.w("$TAG: appops mute failed for $pkg, falling back to player volume")
        val rolledBack = appOps.restore(pkg, uid, originalMode, muteResult.uidModeWritten)
        if (!rolledBack) {
            Ln.w("$TAG: appops rollback failed for $pkg, retaining appops cleanup flag")
        }

        val playerRecord = appOpsRecord.copy(
            kind = AudioMuteKind.PLAYERS,
            uidModeWritten = if (rolledBack) false else muteResult.uidModeWritten,
            needsAppOpsRestore = !rolledBack,
        )
        if (!journal.put(playerRecord)) {
            Ln.w("$TAG: persist player fallback record failed for $pkg")
            if (rolledBack) journal.remove(pkg, uid)
            return false
        }
        if (players.engage(uid)) {
            return true
        }
        if (rolledBack) {
            journal.remove(pkg, uid)
        } else {
            // 双双失败保留 APPOPS 记录待后续清理
            journal.put(appOpsRecord.copy(uidModeWritten = muteResult.uidModeWritten))
        }
        return false
    }

    private fun reassertExisting(existing: AudioMuteRecord): Boolean {
        return when (existing.kind) {
            AudioMuteKind.APPOPS -> {
                if (appOps.check(existing.packageName, existing.uid) == AppOpsManager.MODE_IGNORED) {
                    Ln.i("$TAG: ${existing.packageName} already muted (appops)")
                    true
                } else {
                    val res = appOps.mute(existing.packageName, existing.uid)
                    if (res.muted && res.uidModeWritten && !existing.uidModeWritten) {
                        journal.put(existing.copy(uidModeWritten = true))
                    }
                    res.muted
                }
            }

            AudioMuteKind.PLAYERS -> players.engage(existing.uid)
        }
    }

    private fun unmute(pkg: String): Boolean {
        val records = journal.recordsFor(pkg)
        if (records.isNotEmpty()) {
            var allOk = true
            for (record in records) {
                if (!restoreRecord(record, sameBoot = true)) {
                    allOk = false
                }
            }
            return allOk
        }

        if (migrationGate.isMigrated()) {
            return true
        }

        // 旧版升级首次兜底，成功后再落迁移标记
        val uid = when (val lookup = uidResolver(pkg)) {
            is AppUidResult.Found -> lookup.uid
            AppUidResult.NotInstalled -> {
                migrationGate.markMigrated()
                return true
            }

            is AppUidResult.Error -> return false
        }
        val current = appOps.check(pkg, uid)
        if (current == null || AppOpsHelper.isPlayAudioAudible(current)) {
            migrationGate.markMigrated()
            return true
        }
        Ln.i("$TAG: one-time legacy unmute for $pkg (mode=$current)")
        val ok = appOps.restore(
            packageName = pkg,
            uid = uid,
            originalMode = AppOpsManager.MODE_ALLOWED,
            uidModeWritten = false,
        )
        if (ok) migrationGate.markMigrated()
        return ok
    }

    companion object {
        private const val TAG = "GameAudioMute"
    }

    object AlwaysMigratedGate : LegacyMigrationGate {
        override fun isMigrated(): Boolean = true
        override fun markMigrated() {}
    }
}

object GameAudioMuteController {

    @Volatile
    private var legacyMarkerFile: File? = null

    private val systemAppOps = object : AudioAppOpsPort {
        override fun check(packageName: String, uid: Int): Int? =
            AppOpsHelper.check(AppOps.PLAY_AUDIO, packageName, uid)

        override fun mute(packageName: String, uid: Int): AppOpsHelper.PlayAudioMuteResult =
            AppOpsHelper.mutePlayAudio(packageName, uid)

        override fun restore(
            packageName: String,
            uid: Int,
            originalMode: Int,
            uidModeWritten: Boolean,
        ): Boolean = AppOpsHelper.restorePlayAudio(packageName, uid, originalMode, uidModeWritten)
    }

    private val systemPlayers = object : PlayerVolumePort {
        override fun engage(uid: Int): Boolean = PlayerVolumeFallback.engage(uid)
        override fun restoreVolume(uid: Int): Boolean = PlayerVolumeFallback.restoreVolume(uid)
    }

    private val storeBackedJournal = object : AudioJournalPort {
        private val fallback = LinkedHashMap<String, AudioMuteRecord>()

        override fun recordsFor(packageName: String): List<AudioMuteRecord> =
            if (RecoveryJournalStore.isActive()) {
                RecoveryJournalStore.mutedAudioFor(packageName)
            } else {
                fallback.values.filter { it.packageName == packageName }
            }

        override fun allRecords(): List<AudioMuteRecord> =
            if (RecoveryJournalStore.isActive()) {
                RecoveryJournalStore.allMutedAudio()
            } else {
                fallback.values.toList()
            }

        override fun put(record: AudioMuteRecord): Boolean =
            if (RecoveryJournalStore.isActive()) {
                RecoveryJournalStore.putMutedAudio(record)
            } else {
                fallback[record.key] = record
                true
            }

        override fun remove(packageName: String, uid: Int): Boolean =
            if (RecoveryJournalStore.isActive()) {
                RecoveryJournalStore.removeMutedAudio(packageName, uid)
            } else {
                fallback.remove(AudioMuteRecord.keyOf(packageName, uid))
                true
            }
    }

    private val migrationGate = FileLegacyMigrationGate { legacyMarkerFile }

    private val engine = GameAudioMuteEngine(
        appOps = systemAppOps,
        players = systemPlayers,
        uidResolver = RemoteUtils::resolveAppUid,
        journal = storeBackedJournal,
        migrationGate = migrationGate,
    )

    internal fun bindLegacyMigrationMarker(file: File?) {
        legacyMarkerFile = file
        migrationGate.resetCache()
    }

    fun setMuted(packageName: String, muted: Boolean): Boolean =
        engine.setMuted(packageName, muted)

    fun restoreAll(): Boolean = engine.restoreAll()

    fun restoreStandalone(record: AudioMuteRecord, sameBoot: Boolean): Boolean {
        val targetUid = when (val lookup = RemoteUtils.resolveAppUid(record.packageName)) {
            is AppUidResult.Found -> lookup.uid
            AppUidResult.NotInstalled -> return true
            is AppUidResult.Error -> record.uid
        }
        return when (record.kind) {
            AudioMuteKind.PLAYERS -> {
                val volumeOk = if (sameBoot) PlayerVolumeFallback.restoreVolume(record.uid) else true
                val appOpsOk = if (record.needsAppOpsRestore) {
                    AppOpsHelper.restorePlayAudio(
                        packageName = record.packageName,
                        uid = targetUid,
                        originalMode = record.originalMode,
                        uidModeWritten = record.uidModeWritten,
                    )
                } else {
                    true
                }
                volumeOk && appOpsOk
            }

            AudioMuteKind.APPOPS -> AppOpsHelper.restorePlayAudio(
                packageName = record.packageName,
                uid = targetUid,
                originalMode = record.originalMode,
                uidModeWritten = record.uidModeWritten,
            )
        }
    }
}
