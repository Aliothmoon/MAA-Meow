package com.aliothmoon.maameow.data.core

import android.content.Context
import android.os.ParcelFileDescriptor
import com.aliothmoon.maameow.data.config.MaaPathConfig
import com.aliothmoon.maameow.data.resource.MaaFileSystem
import com.aliothmoon.maameow.data.resource.PackFormat
import com.aliothmoon.maameow.domain.models.ClientResourceProfile
import com.aliothmoon.maameow.domain.service.MaaVfsPaths
import com.aliothmoon.maameow.remote.CoreMount
import com.aliothmoon.maameow.remote.RemoteRuntimePaths
import com.aliothmoon.maameow.utils.log.LogCatalog
import com.aliothmoon.maameow.utils.log.isAccessDenied
import timber.log.Timber
import java.io.File
import java.io.FileNotFoundException

/**
 * 生成交给 worker 的挂载表与 LoadResource 层序
 * worker 读 App 内部文件（files/maa/{ro,sync,stage}），写的输出都在外置（Maa/.out、Maa/crash.log、debug/logcat/core）
 */
class CoreMountPlanner(
    private val context: Context,
    private val pathConfig: MaaPathConfig,
    private val fileSystem: MaaFileSystem,
) {
    /** [mounts] 里的 fd 归调用方，交出后关闭 */
    class Plan(
        val mounts: List<CoreMount>,
        val layers: List<String>,
        val hasCoreLog: Boolean = true,
        val hasFixedOutputs: Boolean = true,
    )

    /** 起 worker 时的整套挂载 */
    fun build(clientType: String, gamePackages: Map<String, String>, overridesEnabled: Boolean): Plan =
        collect(trackOutputs = true) { mounts ->
            addPackMounts(mounts)
            addOutputMounts(mounts)
            mounts += CoreMount(CoreMount.KIND_LOCAL, MaaVfsPaths.USER_DIR, extraPath = RemoteRuntimePaths.WORKER_USER_DIR)
            val gamePackage = stageGamePackage(gamePackages)
            gamePackage?.let { mounts += fileMount("${MaaVfsPaths.GAME_PACKAGE_ROOT}/resource/config.json", it) }
            val hotFiles = addHotUpdateMounts(mounts)
            val overrideFiles = if (overridesEnabled) stageOverrides() else emptyList()
            val overridesRoot = File(pathConfig.stageDir, OVERRIDES)
            overrideFiles.forEach { mounts += fileMount("${MaaVfsPaths.OVERRIDES_ROOT}/$it", File(overridesRoot, it)) }
            layers(clientType, gamePackage != null, hotFiles, overrideFiles.isNotEmpty())
        }

    /**
     * 进程内重载热更：只给 hot_update 节点，worker 先清掉旧的再挂
     * 签名没变才走到这，游戏包与覆盖层沿用起 worker 时的暂存，不再重写、重新镜像
     */
    fun buildHotUpdate(clientType: String, gamePackages: Map<String, String>, overridesEnabled: Boolean): Plan =
        collect { mounts ->
            val hotFiles = addHotUpdateMounts(mounts)
            val hasOverrides = overridesEnabled &&
                CoreLayout.listFiles(File(pathConfig.stageDir, "$OVERRIDES/resource")).isNotEmpty()
            layers(clientType, gamePackages.isNotEmpty(), hotFiles, hasOverrides)
        }

    /** 随开随加，中途失败时已开的 fd 统一关 */
    private inline fun collect(
        trackOutputs: Boolean = false,
        block: (MutableList<CoreMount>) -> List<String>,
    ): Plan {
        val mounts = ArrayList<CoreMount>()
        try {
            val layers = block(mounts)
            return Plan(
                mounts,
                layers,
                hasCoreLog = !trackOutputs || mounts.any { it.role == CoreMount.ROLE_CORE_LOG_SLOT },
                hasFixedOutputs = !trackOutputs || mounts.any { it.role == CoreMount.ROLE_ASST_SLOT0 },
            )
        } catch (e: Throwable) {
            mounts.forEach { runCatching { it.fd?.close() } }
            throw e
        }
    }

    private fun addHotUpdateMounts(mounts: MutableList<CoreMount>): List<String> {
        val hotFiles = CoreLayout.listFiles(pathConfig.syncResourceDir)
        hotFiles.forEach { mounts += fileMount("${MaaVfsPaths.HOT_UPDATE_ROOT}/resource/$it", File(pathConfig.syncResourceDir, it)) }
        return hotFiles
    }

    private fun layers(clientType: String, hasGamePackage: Boolean, hotFiles: List<String>, hasOverrides: Boolean): List<String> {
        val globalClient = clientType.takeIf { ClientResourceProfile.of(it).isNotEmpty() }
        return CoreLayout.layers(
            globalClient = globalClient,
            hasGamePackage = hasGamePackage,
            hotUpdateFiles = hotFiles,
            hasGlobalBase = globalClient != null && fileSystem.list("global/$globalClient/resource").isNotEmpty(),
            hasOverrides = hasOverrides,
        )
    }

    /** 任务参数引用的文件暂存后改写成虚拟路径；返回的挂载随 AppendTask 交出，交出后关闭 fd */
    fun stageTask(type: String, params: String): Pair<String, List<CoreMount>> {
        val staged = CoreLayout.stageTaskFiles(type, params, pathConfig.stageDir)
        val mounts = ArrayList<CoreMount>(staged.files.size)
        try {
            staged.files.forEach { (vpath, file) -> mounts += fileMount(vpath, file) }
        } catch (e: Throwable) {
            mounts.forEach { runCatching { it.fd?.close() } }
            throw e
        }
        return staged.params to mounts
    }

    /** worker 重启后旧任务引用的暂存文件不再需要 */
    fun clearTaskStage() {
        CoreLayout.TASK_BUCKETS.forEach { File(pathConfig.stageDir, it).deleteRecursively() }
    }

    private fun addPackMounts(mounts: MutableList<CoreMount>) {
        mounts += context.assets.openFd(PackFormat.BASE_PACK_FILE_NAME).use { afd ->
            CoreMount(
                CoreMount.KIND_PACK,
                MaaVfsPaths.BASE_RESOURCE_DIR,
                fd = ParcelFileDescriptor.dup(afd.fileDescriptor),
                offset = afd.startOffset,
                length = afd.length,
            )
        }
        // 同一挂载点的第二个 PACK 是上层：资源更新包
        fileSystem.overlayPackPath()?.let(::File)?.takeIf { it.isFile }?.let {
            mounts += CoreMount(CoreMount.KIND_PACK, MaaVfsPaths.BASE_RESOURCE_DIR, fd = openRead(it))
        }
    }

    private fun addOutputMounts(mounts: MutableList<CoreMount>) {
        val out = pathConfig.outDir.apply { mkdirs() }
        val append = ParcelFileDescriptor.MODE_WRITE_ONLY or ParcelFileDescriptor.MODE_CREATE or
            ParcelFileDescriptor.MODE_APPEND
        val rw = ParcelFileDescriptor.MODE_READ_WRITE or ParcelFileDescriptor.MODE_CREATE
        // 任一打不开就整组退回本地输出，不拦 worker 启动
        val outputs = ArrayList<CoreMount>(4)
        try {
            outputs += fixed(MaaVfsPaths.ASST_LOG, CoreMount.ROLE_ASST_SLOT0, File(out, LogCatalog.ASST_SLOT0), append)
            outputs += fixed(MaaVfsPaths.ASST_BAK_LOG, CoreMount.ROLE_ASST_SLOT1, File(out, LogCatalog.ASST_SLOT1), append)
            outputs += fixed(MaaVfsPaths.ASST_CTL, CoreMount.ROLE_ASST_CTL, File(out, LogCatalog.ASST_CTL), rw)
            outputs += fixed(MaaVfsPaths.CRASH_LOG, CoreMount.ROLE_CRASH_LOG, File(pathConfig.rootDir, LogCatalog.CRASH_LOG), append)
            mounts += outputs
        } catch (e: Exception) {
            outputs.forEach { runCatching { it.fd?.close() } }
            Timber.w(e, "open FIXED outputs failed, worker writes outputs locally")
        }
        // 日志环只用于诊断，打不开不能拦住 worker 启动
        mounts += runCatching { CoreMount.coreLogSlots(File(pathConfig.debugDir, LogCatalog.CORE.dir)) }
            .onFailure { Timber.w(it, "open core log ring failed") }
            .getOrDefault(emptyList())
    }

    private fun fixed(vpath: String, role: Int, file: File, mode: Int) =
        CoreMount(CoreMount.KIND_FIXED, vpath, fd = openOutput(file, mode), role = role)

    /** 旧版提权进程留下的 shell 属主文件 App 写不了，目录归 App 能删，删了重建（迁移清理可能还没跑到） */
    private fun openOutput(file: File, mode: Int): ParcelFileDescriptor = try {
        ParcelFileDescriptor.open(file, mode)
    } catch (e: FileNotFoundException) {
        if (!e.isAccessDenied()) throw e
        // 迁移清理可能同时在删，不看 delete 结果
        file.delete()
        ParcelFileDescriptor.open(file, mode)
    }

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
        private const val GAME_PACKAGE = "game_package"
        private const val OVERRIDES = "overrides"
    }
}
