package com.aliothmoon.maameow.remote.internal

import android.content.pm.IPackageManager
import android.content.pm.PackageManager
import android.os.IDeviceIdleController
import com.aliothmoon.maameow.third.FakeContext
import com.aliothmoon.maameow.third.Ln
import com.android.internal.app.IAppOpsService
import rikka.shizuku.SystemServiceHelper
import java.io.File
import java.util.concurrent.TimeUnit

sealed interface AppUidResult {
    data class Found(val uid: Int) : AppUidResult
    data object NotInstalled : AppUidResult
    data class Error(val cause: Throwable) : AppUidResult
}

object RemoteUtils {
    private const val TAG = "RemoteUtils"

    val packageManager: IPackageManager by lazy {
        val binder = SystemServiceHelper.getSystemService("package")
        IPackageManager.Stub.asInterface(binder)
    }

    val appOpsService: IAppOpsService by lazy {
        val binder = SystemServiceHelper.getSystemService("appops")
        IAppOpsService.Stub.asInterface(binder)
    }

    val deviceIdleController: IDeviceIdleController by lazy {
        val binder = SystemServiceHelper.getSystemService("deviceidle")
        IDeviceIdleController.Stub.asInterface(binder)
    }

    fun resolveAppUid(packageName: String): AppUidResult = try {
        AppUidResult.Found(FakeContext.get().packageManager.getApplicationInfo(packageName, 0).uid)
    } catch (_: PackageManager.NameNotFoundException) {
        AppUidResult.NotInstalled
    } catch (e: Throwable) {
        Ln.w("$TAG: resolveAppUid failed for $packageName: ${e.message}")
        AppUidResult.Error(e)
    }

    fun getAppUid(packageName: String): Int = when (val res = resolveAppUid(packageName)) {
        is AppUidResult.Found -> res.uid
        AppUidResult.NotInstalled, is AppUidResult.Error -> -1
    }

    fun shellExec(command: String, timeoutMs: Long = SHELL_TIMEOUT_MS): Int {
        val devNull = File("/dev/null")
        val process = ProcessBuilder("sh", "-c", command)
            .redirectInput(devNull)
            .redirectOutput(devNull)
            .redirectError(devNull)
            .start()
        if (!process.waitFor(timeoutMs, TimeUnit.MILLISECONDS)) {
            process.destroyForcibly()
            Ln.w("$TAG: $command timed out after ${timeoutMs}ms")
            return -1
        }
        val exitCode = process.exitValue()
        Ln.i("$TAG: $command -> exitCode=$exitCode")
        return exitCode
    }

    // 一次授权最多串行两条，两倍须小于 App 侧 15s 卡死判定
    private const val SHELL_TIMEOUT_MS = 5_000L
}
