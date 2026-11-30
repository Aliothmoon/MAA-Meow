package com.aliothmoon.maameow.core

import android.content.Context
import android.content.res.AssetFileDescriptor
import com.aliothmoon.maameow.core.CoreLog as Log
import com.aliothmoon.maameow.data.resource.PackFormat
import com.aliothmoon.maameow.maa.MaaCoreLibrary
import com.sun.jna.Native

/**
 * :maacore 进程内的 libMaaCore.so 托管器与基础资源句柄入口
 *
 * Android 14+ W^X 要求不得向可写目录解压 .so：启用 jna.nounpack=true 直接走只读 nativeLibraryDir
 */
object MaaCoreManager {
    private const val TAG = "MaaCoreManager"

    @Volatile
    private var appContext: Context? = null

    fun init(context: Context) {
        appContext = context.applicationContext
    }

    fun openBasePackAssetFd(): AssetFileDescriptor? {
        val ctx = appContext
        if (ctx == null) {
            Log.e(TAG, "openBasePackAssetFd: appContext not initialized")
            return null
        }
        return runCatching {
            ctx.assets.openFd(PackFormat.BASE_PACK_FILE_NAME)
        }.onFailure {
            Log.e(TAG, "openFd(${PackFormat.BASE_PACK_FILE_NAME}) failed: ${it.message}", it)
        }.getOrNull()
    }

    private val contextLazy: Lazy<MaaCoreLibrary?> = lazy {
        runCatching {
            System.setProperty("jna.nounpack", "true")
            appContext?.cacheDir?.absolutePath?.let { System.setProperty("jna.tmpdir", it) }
            Log.i(TAG, "Loading MaaCore (jna.nounpack=true)...")
            Native.load("MaaCore", MaaCoreLibrary::class.java).also {
                Log.i(TAG, "MaaCore loaded successfully")
            }
        }.onFailure {
            Log.e(TAG, "Failed to load MaaCore: ${it.message}", it)
        }.getOrNull()
    }

    val MaaContext: MaaCoreLibrary? by contextLazy

    val maaService: MaaCoreServiceImpl by lazy { MaaCoreServiceImpl() }
}
