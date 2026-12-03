package com.aliothmoon.maameow.data.config

import android.content.Context
import android.os.Environment
import com.aliothmoon.maameow.constant.MaaFiles.DEBUG
import com.aliothmoon.maameow.constant.MaaFiles.GAME_PACKAGE_DIR
import com.aliothmoon.maameow.constant.MaaFiles.MAA
import com.aliothmoon.maameow.constant.MaaFiles.OVERRIDES
import com.aliothmoon.maameow.constant.MaaFiles.OVERRIDES_ASSET_TASKS
import com.aliothmoon.maameow.constant.MaaFiles.RESOURCE
import com.aliothmoon.maameow.constant.MaaFiles.SCREENSHOTS
import com.aliothmoon.maameow.data.resource.PackFormat
import com.aliothmoon.maameow.domain.service.MaaVfsPaths
import timber.log.Timber
import java.io.File

/**
 * 三层分治存储布局：
 * - Layer 0：base.apk!assets/maa_base.pak（零解压只读基线）
 * - Layer 1：内部 ext4 /data/user/<uId>/<pkg>/files/maa/{ro,sync}
 * - Layer 2：外置 /sdcard/Android/data/<pkg>/files/Maa（MaaCore 的 UserDir，用户数据与可导出日志，进程内固定解析一次）
 */
class MaaPathConfig(
    private val context: Context,
) {
    // ---- Layer 1：内部 ext4（高可靠、不受外置 FUSE 影响）----

    val internalMaaDir: File by lazy {
        File(context.filesDir, "maa").apply { mkdirs() }
    }

    val roDir: File by lazy {
        File(internalMaaDir, "ro").apply { mkdirs() }
    }

    val overlayPackFile: File
        get() = File(roDir, PackFormat.OVERLAY_PACK_FILE_NAME)

    /** maa.plus 在线热更缓存根目录（MaaApiService 直接落盘为标准 resource/tasks/tasks.json 布局） */
    val syncRootDir: File by lazy {
        File(internalMaaDir, "sync").apply { mkdirs() }
    }

    val syncResourceDir: File
        get() = File(syncRootDir, RESOURCE)

    /** worker 读的输入暂存（game_package、overrides、任务引用的文件），worker 重启时整体清理 */
    val stageDir: File
        get() = File(internalMaaDir, "stage")

    /** worker 写的输出（asst 两槽与代际、crash.log），App 预开 fd 交出 */
    val outDir: File by lazy {
        File(internalMaaDir, "out").apply { mkdirs() }
    }

    /** 日志导出等临时压缩包缓存目录 */
    val exportCacheDir: File by lazy {
        File(context.cacheDir, "exports").apply { mkdirs() }
    }

    // ---- Layer 2：外置应用私有目录（进程内只解析一次）----

    /** 外置 Maa 根目录：早期 getExternalFilesDir 返回 null 时退回预期外置路径，挂载后原地可用 */
    val rootDir: String by lazy {
        val ext = context.getExternalFilesDir(null)
            ?: expectedExternalFilesDir().also { Timber.w("getExternalFilesDir returned null, falling back to %s", it) }
        File(ext, MAA).absolutePath.also { Timber.i("StorageLayout: rootDir=%s", it) }
    }

    @Suppress("DEPRECATION")
    private fun expectedExternalFilesDir(): File = runCatching {
        File(Environment.getExternalStorageDirectory(), "Android/data/${context.packageName}/files")
    }.getOrElse {
        File("/storage/emulated/0/Android/data/${context.packageName}/files")
    }

    /** 调试日志目录，即 MaaCore 的 UserDir/debug */
    val debugDir: String by lazy {
        File(rootDir, DEBUG).absolutePath
    }

    /** 调试截图目录（debug/screenshots/） */
    val debugScreenshotsDir: String by lazy {
        File(debugDir, SCREENSHOTS).absolutePath
    }

    /** Android 特化覆盖目录，加载链末位、优先级最高 */
    val overridesDir: String by lazy {
        File(rootDir, OVERRIDES).absolutePath
    }

    val overrideTasksFile: File
        get() = File(rootDir, "$OVERRIDES/$RESOURCE/tasks/tasks.json")

    /** 自定义游戏包名生成的资源覆盖层 */
    val gamePackageDir: String by lazy {
        File(rootDir, GAME_PACKAGE_DIR).absolutePath
    }

    /** 旧版磁盘 resource/ 前缀，已保存的内置作业/基建预设路径据此映射到 VFS */
    private val legacyResourcePrefixes: List<String> by lazy {
        buildSet {
            add("${File(rootDir, RESOURCE).invariantSeparatorsPath}/")
            add("${File(expectedExternalFilesDir(), "$MAA/$RESOURCE").invariantSeparatorsPath}/")
        }.toList()
    }

    /** 将旧版磁盘 resource/ 路径归一化映射至 /maa_vfs/base/resource/ */
    fun normalizeResourcePath(path: String): String {
        if (path.isBlank() || MaaVfsPaths.isVfsPath(path)) return path
        val slashPath = path.replace('\\', '/')
        for (prefix in legacyResourcePrefixes) {
            if (slashPath.startsWith(prefix)) {
                return MaaVfsPaths.baseResourcePath(slashPath.removePrefix(prefix))
            }
        }
        return path
    }

    fun ensureOverridesTemplate(): Boolean {
        val dest = overrideTasksFile
        return dest.isFile || runCatching {
            dest.parentFile?.mkdirs()
            context.assets.open(OVERRIDES_ASSET_TASKS).use { input ->
                dest.outputStream().use { output -> input.copyTo(output) }
            }
            true
        }.onFailure {
            Timber.w(it, "释放内置 overrides 模板失败")
        }.getOrDefault(false)
    }

    val appVersionCode: Long by lazy {
        context.packageManager.getPackageInfo(context.packageName, 0).longVersionCode
    }

    fun ensureDirectories(): Boolean = runCatching {
        roDir.mkdirs()
        syncRootDir.mkdirs()
        val root = File(rootDir)
        root.mkdirs()
        File(debugDir).mkdirs()
        File(root, ".nomedia").createNewFile()
        root.isDirectory
    }.getOrDefault(false)
}
