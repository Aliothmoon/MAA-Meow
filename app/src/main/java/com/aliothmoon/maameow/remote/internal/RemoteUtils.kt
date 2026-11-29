package com.aliothmoon.maameow.remote.internal

import android.content.pm.IPackageManager
import android.content.pm.PackageManager
import android.os.IDeviceIdleController
import com.aliothmoon.maameow.third.FakeContext
import com.aliothmoon.maameow.third.Ln
import com.android.internal.app.IAppOpsService
import rikka.shizuku.SystemServiceHelper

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

    fun shellExec(command: String): Int {
        val process = Runtime.getRuntime().exec(arrayOf("sh", "-c", command))
        val exitCode = process.waitFor()
        Ln.i("$TAG: $command -> exitCode=$exitCode")
        return exitCode
    }
}
