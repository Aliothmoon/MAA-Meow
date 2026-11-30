package com.aliothmoon.maameow.vfs

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.aliothmoon.maameow.constant.MaaApi
import com.aliothmoon.maameow.core.MaaCoreProcessManager
import com.aliothmoon.maameow.data.api.MaaApiService
import com.aliothmoon.maameow.domain.service.MaaVfsPaths
import com.aliothmoon.maameow.data.datasource.ResourcePackRepacker
import com.aliothmoon.maameow.data.resource.PackFormat
import com.aliothmoon.maameow.domain.service.MaaCompositionService
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.koin.core.context.GlobalContext
import java.io.File
import java.io.FileOutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/**
 * 真机验证 APK 内 STORED 定位，以及真实 :maacore 进程中
 * ByteHook + libMaaCore.so 的 AsstSetUserDir / 多层 AsstLoadResource / 重启换包与日志落盘
 */
@RunWith(AndroidJUnit4::class)
class NativeVfsInstrumentedTest {

    @get:Rule
    val tempFolder = TemporaryFolder(InstrumentationRegistry.getInstrumentation().targetContext.cacheDir)

    private val context get() = InstrumentationRegistry.getInstrumentation().targetContext

    @Test
    fun assetOpenFdStoredBasePack() {
        context.assets.openFd(PackFormat.BASE_PACK_FILE_NAME).use { afd ->
            assertTrue("assets/maa_base.pak 必须以 STORED 未压缩方式封装在 APK 中", afd.startOffset > 0L)
            assertTrue(afd.length > PackFormat.HEADER_SIZE)
        }
    }

    @Test
    fun realMaaCoreProcess_mountsVfs_loadsAllLayers_restartsWithResourcePack_andWritesAsstLog() = runBlocking {
        val koin = GlobalContext.get()
        val coreMgr = koin.get<MaaCoreProcessManager>()
        val composition = koin.get<MaaCompositionService>()

        val syncRoot = tempFolder.newFolder("sync")
        val userDir = tempFolder.newFolder("user")
        val debugDir = File(userDir, "debug")

        // 模拟 MaaApiService.DiskCache 直接落盘标准 tasks/tasks.json 布局
        val diskCache = MaaApiService.DiskCache(syncRoot)
        assertTrue(diskCache.put(MaaApi.TASKS_API, """{"StartUp":{"maxTimes":5}}"""))
        assertTrue(diskCache.put(MaaApi.getGlobalTasksApi("YoStarEN"), """{"StartUp":{"maxTimes":6}}"""))

        composition.whenIdle {
            coreMgr.restartProcess()
            val maa = coreMgr.ensureConnected()
            val envOk = maa.initCoreEnv(null, userDir.absolutePath, coreMgr.mainProcessToken, null)
            assertTrue("initCoreEnv + AsstSetUserDir 应成功", envOk)

            // 按生产分层顺序由真实 libMaaCore.so 执行 AsstLoadResource
            assertTrue(maa.LoadResource(MaaVfsPaths.BASE_ROOT))
            assertTrue(maa.LoadResource(syncRoot.absolutePath))
            assertTrue(maa.LoadResource(MaaVfsPaths.globalRoot("YoStarEN")))
            assertTrue(maa.LoadResource(File(syncRoot, "resource/global/YoStarEN").absolutePath))
            // 与 WpfGui 一致，每层都按 tasks/ 目录加载，不能落到 MaaCore 已弃用的根级 tasks.json 分支
            val coreLog = File(debugDir, "asst.log").readText()
            assertFalse("MaaCore 走了已弃用的 resource/tasks.json", coreLog.contains("resource/tasks.json has been deprecated"))

            // 模拟资源更新包构建后重启 :maacore 从干净进程加载 Overlay
            val updateZip = File(tempFolder.root, "res_update.zip")
            ZipOutputStream(FileOutputStream(updateZip)).use { zos ->
                fun put(name: String, text: String) {
                    zos.putNextEntry(ZipEntry(name))
                    zos.write(text.toByteArray(Charsets.UTF_8))
                    zos.closeEntry()
                }
                put("MaaResource-main/resource/version.json", """{"last_updated":"2099-01-01 00:00:00.000"}""")
                put(
                    "MaaResource-main/resource/tasks/overlay_probe.json",
                    """{"MaaVfsOverlayProbe":{"algorithm":"JustReturn","action":"DoNothing"}}""",
                )
            }
            val overlayPack = File(tempFolder.root, "maa_overlay.pak")
            val repacker = ResourcePackRepacker()
            val staged = repacker.stageFromZip(updateZip, overlayPack).getOrThrow()
            repacker.commitStagedPack(staged.stagedFile, overlayPack, staged.result)

            coreMgr.restartProcess()
            val maa2 = coreMgr.ensureConnected()
            assertTrue(
                maa2.initCoreEnv(overlayPack.absolutePath, userDir.absolutePath, coreMgr.mainProcessToken, null)
            )
            val loadedWithOverlay = maa2.LoadResource(MaaVfsPaths.BASE_ROOT)
            val asstLogTail = File(debugDir, "asst.log").takeIf { it.isFile }?.readText()?.takeLast(1200).orEmpty()
            assertTrue("LoadResource with overlay failed; asst.log tail:\n$asstLogTail", loadedWithOverlay)

            // UserDir 是真实目录：日志与头像缓存目录都应直接落在这里
            val asstLog = File(debugDir, "asst.log")
            assertTrue("libMaaCore.so 应把 asst.log 写进 UserDir/debug", asstLog.isFile && asstLog.length() > 0L)
            assertTrue("LoadResource 应建出 UserDir/cache/avatars", File(userDir, "cache/avatars").isDirectory)

            coreMgr.restartProcess()
        }
    }
}
