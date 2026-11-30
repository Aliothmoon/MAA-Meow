package com.aliothmoon.maameow.data.storage

import android.content.Context
import android.content.pm.ApplicationInfo
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.content.res.AssetManager
import android.os.IBinder
import com.aliothmoon.maameow.MaaCoreService
import com.aliothmoon.maameow.RemoteService
import com.aliothmoon.maameow.constant.MaaApi
import com.aliothmoon.maameow.constant.MaaFiles
import com.aliothmoon.maameow.core.MaaCoreProcessManager
import com.aliothmoon.maameow.data.achievement.AchievementRepository
import com.aliothmoon.maameow.data.api.MaaApiService
import com.aliothmoon.maameow.data.config.MaaPathConfig
import com.aliothmoon.maameow.data.model.CopilotConfig
import com.aliothmoon.maameow.data.model.InfrastConfig
import com.aliothmoon.maameow.data.model.TaskParamContext
import com.aliothmoon.maameow.data.model.copilot.CopilotListItem
import com.aliothmoon.maameow.data.preferences.AppSettingsManager
import com.aliothmoon.maameow.data.preferences.TaskChainState
import com.aliothmoon.maameow.data.repository.CopilotRepository
import com.aliothmoon.maameow.data.resource.CopilotResourceProvider
import com.aliothmoon.maameow.data.resource.HotUpdateSync
import com.aliothmoon.maameow.data.resource.ItemHelper
import com.aliothmoon.maameow.data.resource.ResourceDataManager
import com.aliothmoon.maameow.data.resource.dirBackedFileSystem
import com.aliothmoon.maameow.domain.enums.InfrastMode
import com.aliothmoon.maameow.domain.service.LogExportService
import com.aliothmoon.maameow.domain.service.MaaResourceLoader
import com.aliothmoon.maameow.domain.service.MaaVfsPaths
import com.aliothmoon.maameow.manager.RemoteServiceManager
import com.aliothmoon.maameow.manager.ServiceBootLogger
import com.aliothmoon.maameow.schedule.service.ScheduleAlarmManager
import com.aliothmoon.maameow.telemetry.EvidenceFile
import com.aliothmoon.maameow.telemetry.LocalEvidenceStore
import com.aliothmoon.maameow.utils.JsonUtils
import io.mockk.coEvery
import io.mockk.coJustRun
import io.mockk.coVerify
import io.mockk.every
import io.mockk.justRun
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.unmockkObject
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayInputStream
import java.io.File
import java.util.zip.ZipFile

/**
 * JVM 侧编排验证：AsstLoadResource 分层顺序、
 * Copilot 路径只读保护、自定义基建历史路径迁移与日志导出 ZIP
 */
class StorageRefactorIntegrationTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    @After
    fun tearDown() {
        unmockkObject(RemoteServiceManager)
    }

    private fun buildResourceDir(files: Map<String, ByteArray>): File {
        val dir = tempFolder.newFolder("res_dir_${System.nanoTime()}")
        for ((rel, data) in files) {
            File(dir, rel).apply {
                parentFile!!.mkdirs()
                writeBytes(data)
            }
        }
        return dir
    }

    private fun createTestContext(
        apkFile: File,
        internalFiles: File,
        internalCache: File,
        externalFiles: File,
        overrideTemplateText: String = """{"OverrideTask":{"maxTimes":1}}""",
    ): Context {
        val appInfo = ApplicationInfo().apply { sourceDir = apkFile.absolutePath }
        val pkgInfo = mockk<PackageInfo>(relaxed = true) {
            every { longVersionCode } returns 100L
        }
        val pm = mockk<PackageManager>(relaxed = true) {
            every { getPackageInfo(any<String>(), any<Int>()) } returns pkgInfo
        }
        val assets = mockk<AssetManager>(relaxed = true) {
            every { open("overrides/resource/tasks/tasks.json") } answers {
                ByteArrayInputStream(overrideTemplateText.toByteArray(Charsets.UTF_8))
            }
        }
        return mockk(relaxed = true) {
            every { filesDir } returns internalFiles
            every { cacheDir } returns internalCache
            every { packageName } returns "com.aliothmoon.maameow.dev"
            every { applicationInfo } returns appInfo
            every { packageManager } returns pm
            every { getAssets() } returns assets
            every { getExternalFilesDir(null) } returns externalFiles
        }
    }

    @Test
    fun asstLoadResourceOrder_matchesLayerPriority_officialAndGlobal() = runBlocking {
        val resDir = buildResourceDir(
            mapOf(
                "version.json" to """{"last_updated":"2026-11-01 00:00:00.000"}""".toByteArray(),
                "config.json" to """{"version":"1.0","options":{"taskDelay":500},"packageName":{"Official":"com.hypergryph.arknights"},"connection":[{"configName":"General"}]}""".toByteArray(),
                "tasks/tasks.json" to """{"BaseTask":{}}""".toByteArray(),
                "global/YoStarEN/resource/version.json" to """{"last_updated":"2026-11-01 00:00:00.000"}""".toByteArray(),
                "global/YoStarEN/resource/tasks/tasks.json" to """{"EnBaseTask":{}}""".toByteArray(),
            )
        )
        val internalFiles = tempFolder.newFolder("ord_internal")
        val internalCache = tempFolder.newFolder("ord_cache")
        val extFiles = tempFolder.newFolder("ord_ext")
        val ctx = createTestContext(File(tempFolder.root, "fake.apk"), internalFiles, internalCache, extFiles)
        val pathConfig = MaaPathConfig(ctx)

        // MaaApiService 直接落盘标准 tasks/tasks.json 布局（故意在 sync 下放伪造 config.json 验证不污染 game_package）
        val diskCache = MaaApiService.DiskCache(pathConfig.syncRootDir)
        assertTrue(diskCache.put(MaaApi.TASKS_API, """{"HotTask":{}}"""))
        assertTrue(diskCache.put(MaaApi.getGlobalTasksApi("YoStarEN"), """{"EnHotTask":{}}"""))
        File(pathConfig.syncResourceDir, "config.json").writeText("""{"POISON":true}""")

        val fileSystem = dirBackedFileSystem(resDir, pathConfig)

        val loadedLayers = mutableListOf<String>()
        var coreBinder = mockk<IBinder>(relaxed = true)
        fun newCoreService(): MaaCoreService = mockk(relaxed = true) {
            every { asBinder() } returns coreBinder
            every { initCoreEnv(any(), any(), any(), any()) } returns true
            justRun { rebindRemoteService(any()) }
            every { LoadResource(any()) } answers {
                loadedLayers += firstArg<String>()
                true
            }
        }
        var currentCore = newCoreService()
        val coreProcessManager = mockk<MaaCoreProcessManager>(relaxed = true) {
            every { mainProcessToken } returns mockk(relaxed = true)
            every { getOrNull() } answers { currentCore }
            coEvery { ensureConnected(any()) } answers { currentCore }
            coEvery { restartProcess() } answers {
                coreBinder = mockk(relaxed = true)
                currentCore = newCoreService()
            }
        }

        val remoteBinder = mockk<IBinder>(relaxed = true)
        val remoteService = mockk<RemoteService>(relaxed = true) {
            every { asBinder() } returns remoteBinder
        }
        mockkObject(RemoteServiceManager)
        every { RemoteServiceManager.state } returns MutableStateFlow(RemoteServiceManager.ServiceState.Connected(remoteService))
        every { RemoteServiceManager.getInstanceOrNull() } returns remoteService
        coEvery { RemoteServiceManager.useRemoteService<Result<Unit>>(any(), any()) } coAnswers {
            secondArg<suspend (RemoteService) -> Result<Unit>>().invoke(remoteService)
        }

        val gamePackages = MutableStateFlow(mapOf("Official" to "com.custom.ark", "YoStarEN" to "com.custom.en"))
        val overridesEnabled = MutableStateFlow(true)
        val appSettings = mockk<AppSettingsManager>(relaxed = true) {
            every { this@mockk.gamePackages } returns gamePackages
            every { tasksOverrideEnabled } returns overridesEnabled
            every { debugMode } returns MutableStateFlow(false)
            every { forceFullscreenOnVirtualDisplay } returns MutableStateFlow(false)
        }
        val chainState = mockk<TaskChainState>(relaxed = true) { every { clientType } returns "Official" }
        val hotUpdateSync = mockk<HotUpdateSync>(relaxed = true) { every { revision } returns MutableStateFlow(1) }

        val loader = MaaResourceLoader(
            pathConfig = pathConfig,
            appSettings = appSettings,
            chainState = chainState,
            hotUpdateSync = hotUpdateSync,
            fileSystem = fileSystem,
            coreProcessManager = coreProcessManager,
        )

        // 1. 官服：主资源 -> game_package -> maa.plus 独立 sync 目录 -> overrides
        assertTrue(loader.load("Official").isSuccess)
        assertEquals(
            listOf(
                MaaVfsPaths.BASE_ROOT,
                pathConfig.gamePackageDir,
                pathConfig.syncRootDir.absolutePath,
                pathConfig.overridesDir,
            ),
            loadedLayers,
        )
        val gpJson = JsonUtils.common.parseToJsonElement(
            File(pathConfig.gamePackageDir, "resource/config.json").readText()
        ).jsonObject
        assertFalse(gpJson.containsKey("POISON"))
        assertEquals("com.custom.ark", gpJson["packageName"]!!.jsonObject["Official"]!!.jsonPrimitive.content)
        assertTrue(pathConfig.overrideTasksFile.isFile)

        // 2. 切到 YoStarEN：自动重启 :maacore，按顺序加载 6 层
        loadedLayers.clear()
        assertTrue(loader.ensureLoaded("YoStarEN").isSuccess)
        coVerify(exactly = 1) { coreProcessManager.restartProcess() }
        assertEquals(
            listOf(
                MaaVfsPaths.BASE_ROOT,
                pathConfig.gamePackageDir,
                pathConfig.syncRootDir.absolutePath,
                MaaVfsPaths.globalRoot("YoStarEN"),
                File(pathConfig.syncResourceDir, "global/YoStarEN").absolutePath,
                pathConfig.overridesDir,
            ),
            loadedLayers,
        )
    }

    @Test
    fun copilotRepository_infrastRelocation_andLogExportZip_workEndToEnd() = runBlocking {
        val allDayPlan = """
            {
              "name": "243排班",
              "plans": [
                { "name": "空档班", "period": [["0:00", "0:00"]] },
                { "name": "全天主力班", "period": [["0:00", "23:59"]] }
              ]
            }
        """.trimIndent()
        val resDir = buildResourceDir(
            mapOf(
                "version.json" to """{"last_updated":"2026-11-01 00:00:00.000"}""".toByteArray(),
                "copilot/old/legacy_stage.json" to """{"stage_name":"old_1"}""".toByteArray(),
                "copilot/main/1-7.json" to """{"stage_name":"1-7"}""".toByteArray(),
                "copilot/root_doc.json" to """{"stage_name":"root"}""".toByteArray(),
                "custom_infrast/builtin_243.json" to allDayPlan.toByteArray(),
            )
        )
        val internalFiles = tempFolder.newFolder("e2e_internal")
        val internalCache = tempFolder.newFolder("e2e_cache")
        val extFiles = tempFolder.newFolder("e2e_ext")
        val ctx = createTestContext(File(tempFolder.root, "fake.apk"), internalFiles, internalCache, extFiles)
        val pathConfig = MaaPathConfig(ctx)
        val fileSystem = dirBackedFileSystem(resDir, pathConfig)

        // 1. Copilot 读写删与历史 resource/ 路径只读保护
        val repo = CopilotRepository(pathConfig, fileSystem)
        val provider = CopilotResourceProvider(fileSystem)
        val jobPath = repo.saveCopilotJson(42001, """{"stage_name":"SV-9"}""")
        val namedPath = repo.saveCopilotJsonByName("危机合约#1.json", """{"stage_name":"CC-1"}""")
        repo.saveTaskList(listOf(CopilotListItem(name = "SV-9", filePath = jobPath, copilotId = 42001)))
        repo.saveConfig(CopilotConfig(loopTimes = 3))
        repo.saveConfig(CopilotConfig(loopTimes = 7))
        assertEquals(7, repo.loadConfig()?.loopTimes)

        val legacyResCopilot = File(pathConfig.rootDir, "resource/copilot/main/1-7.json").absolutePath
        assertEquals("/maa_vfs/base/resource/copilot/main/1-7.json", repo.toCorePath(legacyResCopilot))
        assertEquals("""{"stage_name":"1-7"}""", repo.readCopilotJson(legacyResCopilot))
        assertFalse(repo.deleteCopilotJson(legacyResCopilot))
        assertTrue(repo.deleteCopilotJson(namedPath))
        assertNull(repo.readCopilotJson(namedPath))

        val tree = provider.loadTree()
        assertEquals(listOf("root_doc.json", "main", "old"), tree.map { it.name })

        // 2. 自定义基建历史路径重定向 + VFS 时间轮换班次解析
        val paramCtx = TaskParamContext(
            node = mockk(relaxed = true),
            clientType = "Official",
            chainAllowsCreditFight = false,
            activityManager = mockk(relaxed = true),
            depotRepository = mockk(relaxed = true),
            operBoxRepository = mockk(relaxed = true),
            itemHelper = ItemHelper(fileSystem),
            resourceDataManager = ResourceDataManager(fileSystem),
            dropsRefresher = mockk(relaxed = true),
            logSink = mockk(relaxed = true),
            vfs = fileSystem,
        )
        val legacyBuiltinPath = File(pathConfig.rootDir, "resource/custom_infrast/builtin_243.json").absolutePath
        val builtinParams = InfrastConfig(
            mode = InfrastMode.Custom,
            customInfrastFile = legacyBuiltinPath,
            customInfrastPlanSelect = -1,
        ).toTaskParams(paramCtx).single()
        val builtinJson = JsonUtils.common.parseToJsonElement(builtinParams.params).jsonObject
        assertEquals("/maa_vfs/base/resource/custom_infrast/builtin_243.json", builtinJson["filename"]!!.jsonPrimitive.content)
        assertEquals(1, builtinJson["plan_index"]!!.jsonPrimitive.content.toInt())

        // 3. ServiceBootLogger 镜像、LocalEvidenceStore 与 LogExportService ZIP 归档
        ServiceBootLogger.init(File(pathConfig.debugDir))
        ServiceBootLogger.event("CONNECT", "backend=SHIZUKU")
        val remoteSrv = mockk<RemoteService>(relaxed = true) {
            every { readRuntimeLogTail("shizuku_launch_debug.log", any()) } returns "spawn ok pid=9999\n"
            every { readRuntimeLogTail("service_boot_debug.log", any()) } returns "boot ready\n"
            every { readRuntimeLogTail("root_launch_debug.log", any()) } returns ""
        }
        ServiceBootLogger.syncFromRemote(remoteSrv)
        File(pathConfig.debugDir, "gui/meow.log").apply { parentFile!!.mkdirs(); writeText("gui line\n") }
        File(pathConfig.rootDir, MaaFiles.MAACORE_CRASH_LOG).writeText("=== FATAL ERROR ===\n")

        val evidenceStore = LocalEvidenceStore(File(pathConfig.debugDir))
        val asstEvidence = EvidenceFile("service_boot_debug.log", "text/plain", core = true)
        assertEquals("boot ready\n", String(evidenceStore.read(asstEvidence, 0, 64), Charsets.UTF_8))
        val crashEvidence = EvidenceFile(MaaFiles.MAACORE_CRASH_LOG, "maacore", core = true)
        assertEquals("=== FATAL ERROR ===\n", String(evidenceStore.read(crashEvidence, 0, 64), Charsets.UTF_8))

        val achievementRepo = mockk<AchievementRepository>(relaxed = true)
        coJustRun { achievementRepo.report(any()) }
        val exportService = LogExportService(
            context = ctx,
            pathConfig = pathConfig,
            fileSystem = fileSystem,
            appSettingsManager = mockk(relaxed = true),
            taskChainState = mockk(relaxed = true),
            achievementRepository = achievementRepo,
            scheduleAlarmManager = mockk<ScheduleAlarmManager>(relaxed = true),
            applicationLogWriter = null,
        )
        val zip = exportService.exportZip()
        assertNotNull(zip)
        ZipFile(zip!!).use { zf ->
            val names = zf.entries().asSequence().map { it.name }.toSet()
            assertTrue(names.contains("device_info.txt"))
            assertTrue(names.contains("service_bind_debug.log"))
            assertTrue(names.contains("shizuku_launch_debug.log"))
            assertTrue(names.contains("service_boot_debug.log"))
            assertTrue(names.contains("gui/meow.log"))
            assertTrue(names.contains(LogExportService.CORE_CRASH_ENTRY))
        }
    }
}
