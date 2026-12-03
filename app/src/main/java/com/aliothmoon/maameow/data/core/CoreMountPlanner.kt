package com.aliothmoon.maameow.data.core

import android.content.Context
import android.os.ParcelFileDescriptor
import com.aliothmoon.maameow.constant.LogConfig
import com.aliothmoon.maameow.data.config.MaaPathConfig
import com.aliothmoon.maameow.data.resource.MaaFileSystem
import com.aliothmoon.maameow.data.resource.PackFormat
import com.aliothmoon.maameow.domain.models.ClientResourceProfile
import com.aliothmoon.maameow.domain.service.MaaVfsPaths
import com.aliothmoon.maameow.remote.CoreMount
import com.aliothmoon.maameow.remote.RemoteRuntimePaths
import com.aliothmoon.maameow.utils.log.RemoteLogRingSlots
import java.io.File

/**
 * 生成交给 worker 的挂载表与 LoadResource 层序
 * worker 只读写 App 内部文件：输入在 files/maa/{ro,sync,stage}，输出在 files/maa/out
 */
class CoreMountPlanner(
    private val context: Context,
    private val pathConfig: MaaPathConfig,
    private val fileSystem: MaaFileSystem,
) {
    /** [mounts] 里的 fd 归调用方，交出后关闭 */
    class Plan(val mounts: List<CoreMount>, val layers: List<String>)

    /** [hotUpdateOnly] 为 true 时只给热更节点，用于进程内重载：先清掉 hot_update 再挂新的 */
    fun build(
        clientType: String,
        gamePackages: Map<String, String>,
        overridesEnabled: Boolean,
        hotUpdateOnly: Boolean = false,
    ): Plan {
        val mounts = ArrayList<CoreMount>()
        try {
            if (!hotUpdateOnly) {
                mounts += packMounts()
                mounts += outputMounts()
                mounts += CoreMount(CoreMount.KIND_LOCAL, MaaVfsPaths.USER_DIR, extraPath = RemoteRuntimePaths.WORKER_USER_DIR)
            }

            val gamePackage = stageGamePackage(gamePackages)
            if (!hotUpdateOnly) {
                gamePackage?.let { mounts += fileMount("${MaaVfsPaths.GAME_PACKAGE_ROOT}/resource/config.json", it) }
            }

            val hotFiles = CoreLayout.listFiles(pathConfig.syncResourceDir)
            hotFiles.forEach { mounts += fileMount("${MaaVfsPaths.HOT_UPDATE_ROOT}/resource/$it", File(pathConfig.syncResourceDir, it)) }

            val overrideFiles = if (overridesEnabled) stageOverrides() else emptyList()
            val overridesRoot = File(pathConfig.stageDir, OVERRIDES)
            if (!hotUpdateOnly) {
                overrideFiles.forEach { mounts += fileMount("${MaaVfsPaths.OVERRIDES_ROOT}/$it", File(overridesRoot, it)) }
            }

            val globalClient = clientType.takeIf { ClientResourceProfile.of(it).isNotEmpty() }
            val layers = CoreLayout.layers(
                globalClient = globalClient,
                hasGamePackage = gamePackage != null,
                hotUpdateFiles = hotFiles,
                hasGlobalBase = globalClient != null && fileSystem.list("global/$globalClient/resource").isNotEmpty(),
                hasOverrides = overrideFiles.isNotEmpty(),
            )
            return Plan(mounts, layers)
        } catch (e: Throwable) {
            mounts.forEach { runCatching { it.fd?.close() } }
            throw e
        }
    }

    /** 任务参数引用的文件暂存后改写成虚拟路径；返回的挂载随 AppendTask 交出，交出后关闭 fd */
    fun stageTask(type: String, params: String): Pair<String, List<CoreMount>> {
        val staged = CoreLayout.stageTaskFiles(type, params, pathConfig.stageDir)
        return staged.params to staged.files.map { (vpath, file) -> fileMount(vpath, file) }
    }

    /** worker 重启后旧任务引用的暂存文件不再需要 */
    fun clearTaskStage() {
        CoreLayout.TASK_BUCKETS.forEach { File(pathConfig.stageDir, it).deleteRecursively() }
    }

    private fun packMounts(): List<CoreMount> {
        val base = context.assets.openFd(PackFormat.BASE_PACK_FILE_NAME).use { afd ->
            CoreMount(
                CoreMount.KIND_PACK,
                MaaVfsPaths.BASE_RESOURCE_DIR,
                fd = ParcelFileDescriptor.dup(afd.fileDescriptor),
                offset = afd.startOffset,
                length = afd.length,
            )
        }
        // 同一挂载点的第二个 PACK 是上层：资源更新包
        val overlay = fileSystem.overlayPackPath()?.let(::File)?.takeIf { it.isFile }?.let {
            CoreMount(CoreMount.KIND_PACK, MaaVfsPaths.BASE_RESOURCE_DIR, fd = openRead(it))
        }
        return listOfNotNull(base, overlay)
    }

    private fun outputMounts(): List<CoreMount> {
        val out = pathConfig.outDir.apply { mkdirs() }
        val append = ParcelFileDescriptor.MODE_WRITE_ONLY or ParcelFileDescriptor.MODE_CREATE or
            ParcelFileDescriptor.MODE_APPEND
        val rw = ParcelFileDescriptor.MODE_READ_WRITE or ParcelFileDescriptor.MODE_CREATE
        // worker 自身日志环：旧→新排好，最后一个续写；不能 O_TRUNC，重启 worker 不抹掉崩前日志
        val coreSlots = RemoteLogRingSlots.orderOldestToNewest(coreLogSlots(out)).mapIndexed { order, file ->
            CoreMount(
                CoreMount.KIND_FIXED,
                "${MaaVfsPaths.USER_DIR}/.core_log/$order",
                fd = ParcelFileDescriptor.open(file, append),
                role = CoreMount.ROLE_CORE_LOG_SLOT,
                offset = order.toLong(),
                length = LogConfig.CORE_LOG_SEGMENT_BYTES,
            )
        }
        return listOf(
            fixed(MaaVfsPaths.ASST_LOG, CoreMount.ROLE_ASST_SLOT0, File(out, ASST_SLOT0), append),
            fixed(MaaVfsPaths.ASST_BAK_LOG, CoreMount.ROLE_ASST_SLOT1, File(out, ASST_SLOT1), append),
            fixed(MaaVfsPaths.ASST_CTL, CoreMount.ROLE_ASST_CTL, File(out, ASST_CTL), rw),
            fixed(MaaVfsPaths.CRASH_LOG, CoreMount.ROLE_CRASH_LOG, File(out, CRASH_LOG), append),
        ) + coreSlots
    }

    private fun fixed(vpath: String, role: Int, file: File, mode: Int) =
        CoreMount(CoreMount.KIND_FIXED, vpath, fd = ParcelFileDescriptor.open(file, mode), role = role)

    private fun fileMount(vpath: String, file: File) = CoreMount(CoreMount.KIND_FILE, vpath, fd = openRead(file))

    private fun openRead(file: File) = ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY)

    private fun stageGamePackage(overrides: Map<String, String>): File? {
        val file = File(pathConfig.stageDir, "$GAME_PACKAGE/resource/config.json")
        if (overrides.isEmpty()) {
            file.parentFile?.parentFile?.deleteRecursively()
            return null
        }
        val base = fileSystem.readUtf8("config.json")
            ?: throw IllegalStateException("config.json missing from MaaFileSystem")
        CoreLayout.writeReplacing(file, CoreLayout.gamePackageConfig(base, overrides).toByteArray())
        return file
    }

    /** 外置 overrides（用户可编辑）对齐到暂存区，返回相对 overrides 根的文件列表 */
    private fun stageOverrides(): List<String> {
        pathConfig.ensureOverridesTemplate()
        return CoreLayout.mirror(File(pathConfig.overridesDir, "resource"), File(pathConfig.stageDir, "$OVERRIDES/resource"))
            .map { "resource/$it" }
    }

    companion object {
        fun coreLogSlots(outDir: File): List<File> =
            (0 until LogConfig.CORE_LOG_MAX_FILES).map { File(outDir, "core.$it.log") }

        const val ASST_SLOT0 = "asst.0.log"
        const val ASST_SLOT1 = "asst.1.log"
        const val ASST_CTL = "asst.ctl"
        const val CRASH_LOG = "crash.log"
        private const val GAME_PACKAGE = "game_package"
        private const val OVERRIDES = "overrides"
    }
}
