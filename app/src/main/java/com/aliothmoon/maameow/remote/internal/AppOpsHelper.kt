package com.aliothmoon.maameow.remote.internal

import android.app.AppOpsManager
import android.os.Process
import com.aliothmoon.maameow.third.Ln
import com.android.internal.app.IAppOpsService

/** 走 binder：`appops set` 底层是同一个 setMode，还拿不到结果 */
object AppOpsHelper {
    private const val TAG = "AppOpsHelper"

    /** 读当前生效 mode；本机没有该 op 或读取失败返回 null */
    fun check(
        op: AppOp,
        packageName: String,
        uid: Int,
        service: () -> IAppOpsService = RemoteUtils::appOpsService,
    ): Int? {
        val code = op.code ?: return null
        return runCatching { service().checkOperation(code, uid, packageName) }
            .onFailure { Ln.w("$TAG: check ${op.label} failed for $packageName: ${it.message}") }
            .getOrNull()
    }

    /** 写完读回才算成功；uid 无效时 setMode 静默丢弃且读回未必分得出，先挡掉 */
    fun set(
        op: AppOp,
        packageName: String,
        uid: Int,
        mode: Int,
        service: () -> IAppOpsService = RemoteUtils::appOpsService,
    ): Boolean {
        val code = op.code ?: run {
            Ln.i("$TAG: ${op.label} unavailable, skip")
            return false
        }
        if (uid < Process.FIRST_APPLICATION_UID) {
            Ln.w("$TAG: ${op.label} $packageName invalid uid=$uid, skip")
            return false
        }
        val before = check(op, packageName, uid, service)
        if (before == mode) return true
        // 分开写，uid 级失败不连累包级
        if (op.uidScoped) {
            runCatching { service().setUidMode(code, uid, mode) }
                .onFailure { Ln.w("$TAG: setUidMode ${op.label} failed for $packageName: ${it.message}") }
        }
        runCatching { service().setMode(code, uid, packageName, mode) }
            .onFailure { Ln.w("$TAG: setMode ${op.label} failed for $packageName: ${it.message}") }
        val after = check(op, packageName, uid, service)
        if (after == mode) {
            Ln.i("$TAG: ${op.label} $packageName $before -> $after")
            return true
        }
        Ln.w("$TAG: ${op.label} $packageName $before -> $after, want $mode")
        return false
    }

    /**
     * 将该包 AppOps 恢复为系统默认（`appops reset <package>`）。
     * 成功条件：PLAY_AUDIO 不再是 IGNORED；读不到 mode 时以 shell exitCode 为准。
     */
    fun resetPackage(packageName: String): Boolean {
        val exitCode = RemoteUtils.shellExec("appops reset $packageName")
        val uid = RemoteUtils.getAppUid(packageName)
        if (uid < 0) {
            Ln.w("$TAG: reset $packageName exit=$exitCode, cannot verify mode (no uid)")
            return exitCode == 0
        }
        val mode = check(AppOps.PLAY_AUDIO, packageName, uid)
        if (mode == null) {
            Ln.w("$TAG: reset $packageName exit=$exitCode, checkOperation failed")
            return exitCode == 0
        }
        val restored = isPlayAudioRestored(mode)
        if (restored) {
            Ln.i("$TAG: reset $packageName ok (mode=$mode, exit=$exitCode)")
        } else {
            Ln.w("$TAG: reset $packageName still muted (mode=$mode, exit=$exitCode)")
        }
        return restored
    }

    internal fun isPlayAudioRestored(mode: Int): Boolean = isPlayAudioAudible(mode)

    /** AudioFlinger 只认 MODE_ALLOWED(0)，MODE_DEFAULT(3) 仍会静音 */
    internal fun isPlayAudioAudible(mode: Int): Boolean = mode == AppOpsManager.MODE_ALLOWED

    internal fun isPlayAudioMuted(mode: Int): Boolean =
        mode == AppOpsManager.MODE_IGNORED || mode == AppOpsManager.MODE_ERRORED

    data class PlayAudioMuteResult(
        val muted: Boolean,
        val uidModeWritten: Boolean,
    )

    fun mutePlayAudio(
        packageName: String,
        uid: Int,
        service: () -> IAppOpsService = RemoteUtils::appOpsService,
        op: AppOp = AppOps.PLAY_AUDIO,
    ): PlayAudioMuteResult {
        val code = op.code ?: run {
            Ln.i("$TAG: ${op.label} unavailable, skip")
            return PlayAudioMuteResult(muted = false, uidModeWritten = false)
        }
        if (uid < Process.FIRST_APPLICATION_UID) {
            Ln.w("$TAG: ${op.label} $packageName invalid uid=$uid, skip")
            return PlayAudioMuteResult(muted = false, uidModeWritten = false)
        }
        if (check(op, packageName, uid, service) == AppOpsManager.MODE_IGNORED) {
            return PlayAudioMuteResult(muted = true, uidModeWritten = false)
        }

        runCatching { service().setMode(code, uid, packageName, AppOpsManager.MODE_IGNORED) }
            .onFailure { Ln.w("$TAG: setMode ${op.label} ignore failed for $packageName: ${it.message}") }
        if (check(op, packageName, uid, service) == AppOpsManager.MODE_IGNORED) {
            Ln.i("$TAG: ${op.label} $packageName -> IGNORED (pkg)")
            return PlayAudioMuteResult(muted = true, uidModeWritten = false)
        }

        val uidOk = runCatching {
            service().setUidMode(code, uid, AppOpsManager.MODE_IGNORED)
            true
        }.onFailure {
            Ln.w("$TAG: setUidMode ${op.label} ignore failed for $packageName: ${it.message}")
        }.getOrDefault(false)
        val after = check(op, packageName, uid, service)
        if (after == AppOpsManager.MODE_IGNORED) {
            Ln.i("$TAG: play_audio $packageName -> IGNORED (uid+pkg)")
            return PlayAudioMuteResult(muted = true, uidModeWritten = true)
        }
        Ln.w("$TAG: play_audio $packageName mute failed, after=$after")
        return PlayAudioMuteResult(muted = false, uidModeWritten = uidOk)
    }

    fun restorePlayAudio(
        packageName: String,
        uid: Int,
        originalMode: Int,
        uidModeWritten: Boolean,
        service: () -> IAppOpsService = RemoteUtils::appOpsService,
        resetFallback: (String) -> Boolean = ::resetPackage,
        op: AppOp = AppOps.PLAY_AUDIO,
    ): Boolean {
        val code = op.code ?: return resetFallback(packageName)
        if (uid < Process.FIRST_APPLICATION_UID) {
            Ln.w("$TAG: restore ${op.label} $packageName invalid uid=$uid")
            return false
        }
        val before = check(op, packageName, uid, service)
        if (before != null && isPlayAudioAudible(before) && !uidModeWritten) {
            return true
        }

        // opToDefaultMode(OP_PLAY_AUDIO) == MODE_ALLOWED，写它才会清掉覆写
        val targetMode = originalMode.takeIf(::isPlayAudioAudible) ?: AppOpsManager.MODE_ALLOWED
        if (uidModeWritten) {
            runCatching { service().setUidMode(code, uid, AppOpsManager.MODE_ALLOWED) }
                .onFailure { Ln.w("$TAG: clear uidMode ${op.label} failed for $packageName: ${it.message}") }
        }
        runCatching { service().setMode(code, uid, packageName, targetMode) }
            .onFailure { Ln.w("$TAG: restore setMode($targetMode) failed for $packageName: ${it.message}") }
        val afterPkg = check(op, packageName, uid, service)
        if (afterPkg != null && isPlayAudioAudible(afterPkg)) {
            Ln.i("$TAG: ${op.label} $packageName restored $before -> $afterPkg")
            return true
        }

        if (!uidModeWritten) {
            runCatching { service().setUidMode(code, uid, AppOpsManager.MODE_ALLOWED) }
                .onFailure { Ln.w("$TAG: fallback setUidMode ${op.label} failed for $packageName: ${it.message}") }
            runCatching { service().setMode(code, uid, packageName, AppOpsManager.MODE_ALLOWED) }
                .onFailure { Ln.w("$TAG: fallback setMode ${op.label} failed for $packageName: ${it.message}") }
            val afterBoth = check(op, packageName, uid, service)
            if (afterBoth != null && isPlayAudioAudible(afterBoth)) {
                Ln.i("$TAG: ${op.label} $packageName restored $before -> $afterBoth (uid+pkg)")
                return true
            }
            Ln.w("$TAG: precise play_audio restore failed for $packageName (after=$afterBoth), fallback to reset")
        } else {
            Ln.w("$TAG: precise play_audio restore failed for $packageName (after=$afterPkg), fallback to reset")
        }
        return resetFallback(packageName)
    }
}
