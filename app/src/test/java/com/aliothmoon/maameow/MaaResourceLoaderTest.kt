package com.aliothmoon.maameow

import android.os.DeadObjectException
import android.os.IBinder
import com.aliothmoon.maameow.core.MaaCoreProcessManager
import com.aliothmoon.maameow.data.config.MaaPathConfig
import com.aliothmoon.maameow.data.preferences.AppSettingsManager
import com.aliothmoon.maameow.data.preferences.TaskChainState
import com.aliothmoon.maameow.data.resource.MaaFileSystem
import com.aliothmoon.maameow.data.resource.ResourceDataManager
import com.aliothmoon.maameow.domain.models.ClientResourceProfile
import com.aliothmoon.maameow.domain.service.HotUpdateGate
import com.aliothmoon.maameow.domain.service.MaaResourceLoader
import com.aliothmoon.maameow.domain.service.MaaVfsPaths
import com.aliothmoon.maameow.manager.RemoteServiceManager
import com.aliothmoon.maameow.utils.JsonUtils
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.coVerifyOrder
import io.mockk.every
import io.mockk.justRun
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.unmockkObject
import io.mockk.verify
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files
import java.util.concurrent.atomic.AtomicBoolean

class MaaResourceLoaderTest {

    @After
    fun tearDown() {
        unmockkObject(RemoteServiceManager)
    }

    @Test
    fun ensureLoaded_reloads_afterHotUpdateCommitted() = runBlocking {
        withEnv { env ->
            assertTrue(env.loader.load("Official").isSuccess)
            env.loadedDirs.clear()
            assertTrue(env.loader.ensureLoaded("Official").isSuccess)
            assertTrue(env.loadedDirs.isEmpty())

            env.hotUpdateRevision.value++
            assertTrue(env.loader.ensureLoaded("Official").isSuccess)
            assertTrue(env.loadedDirs.isNotEmpty())
            coVerify(exactly = 1) { env.coreProcessManager.restartProcess() }
            verify(exactly = 0) { RemoteServiceManager.unbind() }
        }
    }

    @Test
    fun permanentFailure_retriesOnlyAfterFilesChange() = runBlocking {
        withEnv { env ->
            env.resourceReady.set(false)
            assertTrue(env.loader.load("Official").isFailure)
            assertTrue((env.loader.state.value as MaaResourceLoader.State.Failed).permanent)

            env.resourceReady.set(true)
            assertTrue(env.loader.ensureLoaded("Official").isFailure)
            assertTrue(env.loadedDirs.isEmpty())

            env.resourceRevision.value++
            assertTrue(env.loader.ensureLoaded("Official").isSuccess)
            assertTrue(env.loadedDirs.isNotEmpty())
        }
    }

    @Test
    fun ensureLoaded_reloads_afterResourceUpdated() = runBlocking {
        withEnv { env ->
            assertTrue(env.loader.load("Official").isSuccess)
            env.loadedDirs.clear()

            env.resourceRevision.value++
            assertTrue(env.loader.ensureLoaded("Official").isSuccess)
            assertTrue(env.loadedDirs.isNotEmpty())
        }
    }

    @Test
    fun load_usesVfsPaths_andNeverTouchesLocalTmp() = runBlocking {
        withEnv { env ->
            assertTrue(env.loader.load("Official").isSuccess)
            assertEquals(MaaVfsPaths.BASE_ROOT, env.loadedDirs.first())
            assertTrue(env.loadedDirs.contains(File(env.rootDir, "internal/sync").absolutePath))
            assertTrue(env.loadedDirs.none { it.startsWith("/data/local/tmp") })
        }
    }

    @Test
    fun load_keepsTransientCoreFailureRetryable() = runBlocking {
        withEnv { env ->
            env.coreConnectFails.set(true)
            assertTrue(env.loader.load("Official").isFailure)
            val state = env.loader.state.value as MaaResourceLoader.State.Failed
            assertFalse(state.permanent)
        }
    }

    @Test
    fun load_addsGamePackageLayerRightAfterMain_whenCustomized() = runBlocking {
        withEnv(gamePackages = mapOf("YoStarJP" to "com.example.jp")) { env ->
            assertTrue(env.loader.load("YoStarJP").isSuccess)
            assertEquals(MaaVfsPaths.BASE_ROOT, env.loadedDirs[0])
            assertEquals("game_package", File(env.loadedDirs[1]).name)
            assertTrue(File(env.loadedDirs[1], "resource/config.json").isFile)
        }
    }

    @Test
    fun load_skipsAndClearsGamePackageLayer_whenNotCustomized() = runBlocking {
        withEnv { env ->
            val stale = File(env.rootDir, "game_package/resource/config.json")
            stale.parentFile!!.mkdirs()
            stale.writeText("{}")

            assertTrue(env.loader.load("Official").isSuccess)
            assertTrue(env.loadedDirs.none { it.contains("game_package") })
            assertFalse(stale.exists())
        }
    }

    @Test
    fun load_runsElevatedSetupBeforeReady() = runBlocking {
        withEnv { env ->
            assertTrue(env.loader.load("Official").isSuccess)
            verify(exactly = 1) { env.currentService().setup() }
            verify(exactly = 1) { env.currentService().setForceFullscreenOnVirtualDisplay(false) }
        }
    }

    @Test
    fun load_usesExternalMaaRootAsCoreUserDir() = runBlocking {
        withEnv { env ->
            assertTrue(env.loader.load("Official").isSuccess)
            val core = env.coreProcessManager.getOrNull()
            assertNotNull(core)
            verify(exactly = 1) { core!!.initCoreEnv(null, env.rootDir.absolutePath, any(), any()) }
        }
    }

    @Test
    fun loadedCoreOrNull_rejectsFreshCoreThatNeverLoadedResources() = runBlocking {
        withEnv { env ->
            assertTrue(env.loader.load("Official").isSuccess)
            assertNotNull(env.loader.loadedCoreOrNull())

            env.coreProcessManager.restartProcess()
            env.coreProcessManager.ensureConnected()
            assertNull(env.loader.loadedCoreOrNull())
        }
    }

    @Test
    fun ensureLoaded_reloads_afterGamePackagesChanged() = runBlocking {
        withEnv { env ->
            assertTrue(env.loader.load("Official").isSuccess)
            env.loadedDirs.clear()

            env.gamePackages.value = mapOf("Official" to "com.example.cn")
            assertTrue(env.loader.ensureLoaded("Official").isSuccess)
            assertEquals("game_package", File(env.loadedDirs[1]).name)
            coVerify(exactly = 1) { env.coreProcessManager.restartProcess() }

            env.loadedDirs.clear()
            assertTrue(env.loader.ensureLoaded("Official").isSuccess)
            assertTrue(env.loadedDirs.isEmpty())
        }
    }

    @Test
    fun gamePackageConfig_keepsRequiredFields_andOnlyOverridesPackageName() {
        val config = JsonUtils.common.parseToJsonElement(
            MaaResourceLoader.gamePackageConfig(BASE_CONFIG, mapOf("YoStarKR" to "com.example.kr"))
        ).jsonObject

        assertEquals(setOf("version", "options", "packageName", "connection"), config.keys)
        assertEquals(JsonUtils.common.parseToJsonElement(BASE_CONFIG).jsonObject["options"], config["options"])
        assertEquals(
            mapOf("YoStarKR" to "com.example.kr"),
            config.getValue("packageName").jsonObject.mapValues { it.value.jsonPrimitive.content },
        )
        assertTrue(config.getValue("connection").jsonArray.isEmpty())
    }

    @Test
    fun resourceProfile_groupsBaseOnlyClientsTogether() {
        assertEquals("", ClientResourceProfile.of(""))
        assertEquals("", ClientResourceProfile.of("Official"))
        assertEquals("", ClientResourceProfile.of("Bilibili"))
        assertEquals("YoStarJP", ClientResourceProfile.of("YoStarJP"))
        assertEquals("YoStarEN", ClientResourceProfile.of("YoStarEN"))
        assertEquals("txwy", ClientResourceProfile.of("txwy"))
    }

    @Test
    fun load_restartsOnlyCoreProcess_andKeepsElevatedServiceAlive_whenSwitchingProfile() = runBlocking {
        withEnv { env ->
            assertTrue(env.loader.load("YoStarJP").isSuccess)
            coVerify(exactly = 0) { env.coreProcessManager.restartProcess() }

            assertTrue(env.loader.load("Official").isSuccess)
            coVerify(exactly = 1) { env.coreProcessManager.restartProcess() }
            verify(exactly = 0) { RemoteServiceManager.unbind() }
        }
    }

    @Test
    fun load_keepsCoreProcess_whenSwitchingBetweenBaseOnlyClients() = runBlocking {
        withEnv { env ->
            assertTrue(env.loader.load("Official").isSuccess)
            assertTrue(env.loader.load("Bilibili").isSuccess)
            assertTrue(env.loader.load("Official").isSuccess)
            coVerify(exactly = 0) { env.coreProcessManager.restartProcess() }
        }
    }

    @Test
    fun load_dropsGlobalOverride_afterSwitchingBackToOfficial() = runBlocking {
        withEnv { env ->
            val jpSyncDir = File(env.rootDir, "internal/sync/resource/global/YoStarJP").absolutePath
            env.loader.load("YoStarJP")
            assertTrue(env.loadedDirs.contains(MaaVfsPaths.globalRoot("YoStarJP")))
            assertTrue(env.loadedDirs.contains(jpSyncDir))

            env.loadedDirs.clear()
            env.loader.load("Official")
            assertTrue(env.loadedDirs.none { it.contains("YoStarJP") })

            env.loadedDirs.clear()
            env.loader.load("YoStarJP")
            assertTrue(env.loadedDirs.contains(MaaVfsPaths.globalRoot("YoStarJP")))
            assertTrue(env.loadedDirs.contains(jpSyncDir))
            coVerify(exactly = 2) { env.coreProcessManager.restartProcess() }
        }
    }

    @Test
    fun ensureLoaded_reloads_whenRequestedClientDiffersFromLoadedOne() = runBlocking {
        withEnv { env ->
            assertTrue(env.loader.load("YoStarJP").isSuccess)
            assertTrue(env.loader.state.value is MaaResourceLoader.State.Ready)

            assertTrue(env.loader.ensureLoaded("Official").isSuccess)
            coVerify(exactly = 1) { env.coreProcessManager.restartProcess() }

            env.loadedDirs.clear()
            assertTrue(env.loader.ensureLoaded("Bilibili").isSuccess)
            coVerify(exactly = 1) { env.coreProcessManager.restartProcess() }
            assertTrue(env.loadedDirs.isEmpty())
        }
    }

    @Test
    fun reset_forgetsLoadedClient_soNextLoadDoesNotRestart() = runBlocking {
        withEnv { env ->
            assertTrue(env.loader.load("YoStarJP").isSuccess)
            env.loader.reset()
            assertTrue(env.loader.state.value is MaaResourceLoader.State.NotLoaded)

            assertTrue(env.loader.load("Official").isSuccess)
            coVerify(exactly = 0) { env.coreProcessManager.restartProcess() }
        }
    }

    @Test
    fun load_dropsReadyState_whenCoreDoesNotComeBackAfterProfileSwitch() = runBlocking {
        withEnv { env ->
            assertTrue(env.loader.load("YoStarJP").isSuccess)
            assertTrue(env.loader.state.value is MaaResourceLoader.State.Ready)

            env.coreConnectFails.set(true)
            assertTrue(env.loader.load("Official").isFailure)
            assertTrue(env.loader.state.value is MaaResourceLoader.State.NotLoaded)

            env.coreConnectFails.set(false)
            env.loadedDirs.clear()
            assertTrue(env.loader.load("Official").isSuccess)
            assertTrue(env.loadedDirs.isNotEmpty())
            coVerify(exactly = 1) { env.coreProcessManager.restartProcess() }
        }
    }

    @Test
    fun invalidate_keepsLoadedClient_soProfileSwitchStillRestarts() = runBlocking {
        withEnv { env ->
            assertTrue(env.loader.load("YoStarJP").isSuccess)

            env.loader.invalidate()
            assertTrue(env.loader.state.value is MaaResourceLoader.State.NotLoaded)

            assertTrue(env.loader.load("Official").isSuccess)
            coVerify(exactly = 1) { env.coreProcessManager.restartProcess() }
        }
    }

    @Test
    fun invalidate_restartsCoreForCleanTaskData_whenReloading() = runBlocking {
        withEnv { env ->
            assertTrue(env.loader.load("YoStarJP").isSuccess)
            env.loader.invalidate()

            env.loadedDirs.clear()
            assertTrue(env.loader.load("YoStarJP").isSuccess)
            coVerify(exactly = 1) { env.coreProcessManager.restartProcess() }
            assertTrue(env.loadedDirs.any { it.contains("YoStarJP") })
        }
    }

    @Test
    fun ensureLoaded_restartsCore_whenElevatedServiceReplaced() = runBlocking {
        withEnv { env ->
            assertTrue(env.loader.load("Official").isSuccess)
            env.replaceService()
            env.loadedDirs.clear()

            assertTrue(env.loader.ensureLoaded("Official").isSuccess)
            assertTrue(env.loader.state.value is MaaResourceLoader.State.Ready)
            assertTrue(env.loadedDirs.contains(MaaVfsPaths.BASE_ROOT))
            coVerify(exactly = 1) { env.coreProcessManager.restartProcess() }
        }
    }

    @Test
    fun prewarmCore_overlapsLoadResource_soSubsequentLoadRebindsDirectly() = runBlocking {
        withEnv { env ->
            env.markLegacyPurged()
            env.loader.prewarmCore("Official")
            assertTrue(env.loadedDirs.contains(MaaVfsPaths.BASE_ROOT))
            assertTrue(env.loader.state.value is MaaResourceLoader.State.NotLoaded)

            env.loadedDirs.clear()
            assertTrue(env.loader.load("Official").isSuccess)
            assertTrue(env.loader.state.value is MaaResourceLoader.State.Ready)
            assertTrue(env.loadedDirs.isEmpty())
            coVerify(exactly = 0) { env.coreProcessManager.restartProcess() }
        }
    }

    @Test
    fun prewarmCore_waitsForLegacyPurge_andLoadPurgesOnceBeforeStartingCore() = runBlocking {
        withEnv { env ->
            env.loader.prewarmCore("Official")
            assertTrue(env.loadedDirs.isEmpty())
            coVerify(exactly = 0) { env.coreProcessManager.ensureConnected(any()) }

            assertTrue(env.loader.load("Official").isSuccess)
            val service = env.currentService()
            coVerifyOrder {
                service.purgeLegacyElevatedFiles(env.rootDir.absolutePath)
                env.coreProcessManager.ensureConnected(any())
            }
            assertTrue(env.legacyPurgeMarker().isFile)

            env.loader.invalidate()
            assertTrue(env.loader.load("Official").isSuccess)
            verify(exactly = 1) { service.purgeLegacyElevatedFiles(any()) }
        }
    }

    @Test
    fun legacyPurge_restartsCoreAlreadyHoldingOldFiles_whenItDeletesAnything() = runBlocking {
        withEnv { env ->
            every { env.currentService().purgeLegacyElevatedFiles(any()) } throws IllegalStateException("binder died") andThen 2
            assertTrue(env.loader.load("Official").isSuccess)
            assertFalse(env.legacyPurgeMarker().isFile)
            coVerify(exactly = 0) { env.coreProcessManager.restartProcess() }

            assertTrue(env.loader.load("Official").isSuccess)
            assertTrue(env.legacyPurgeMarker().isFile)
            coVerify(exactly = 1) { env.coreProcessManager.restartProcess() }
        }
    }

    @Test
    fun resetIfStale_keepsReady_forSameService() = runBlocking {
        withEnv { env ->
            assertTrue(env.loader.load("Official").isSuccess)
            assertFalse(env.loader.resetIfStale(RemoteServiceManager.getInstanceOrNull()!!))
            assertTrue(env.loader.state.value is MaaResourceLoader.State.Ready)
        }
    }

    @Test
    fun resetIfStale_dropsReadyAndInvalidatesCore_whenServiceReplaced() = runBlocking {
        withEnv { env ->
            assertTrue(env.loader.load("YoStarJP").isSuccess)
            val fresh = env.replaceService()

            assertTrue(env.loader.resetIfStale(fresh))
            assertTrue(env.loader.state.value is MaaResourceLoader.State.NotLoaded)
            assertNull(env.loader.loadedCoreOrNull())
            assertTrue(env.loader.load("YoStarJP").isSuccess)
            coVerify(exactly = 1) { env.coreProcessManager.restartProcess() }
        }
    }

    @Test
    fun onRemoteServiceDisconnected_restartsCore_evenForSameClient() = runBlocking {
        withEnv { env ->
            assertTrue(env.loader.load("YoStarJP").isSuccess)

            env.loader.onRemoteServiceDisconnected()
            assertTrue(env.loader.state.value is MaaResourceLoader.State.NotLoaded)
            assertNull(env.loader.loadedCoreOrNull())

            assertTrue(env.loader.load("YoStarJP").isSuccess)
            coVerify(exactly = 1) { env.coreProcessManager.restartProcess() }

            env.loader.onRemoteServiceDisconnected()
            assertTrue(env.loader.load("Official").isSuccess)
            coVerify(exactly = 2) { env.coreProcessManager.restartProcess() }
        }
    }

    @Test
    fun remoteConnectFailure_wrappedAsRemoteServiceConnectException_whileCoreLoadFailureIsNot() = runBlocking {
        withEnv { env ->
            every { env.currentService().setup() } throws SecurityException("Permission Denial: newProcess")
            val connectFailure = env.loader.load("Official")
            assertTrue(connectFailure.isFailure)
            val wrapped = connectFailure.exceptionOrNull()
            assertTrue(wrapped is MaaResourceLoader.RemoteServiceConnectException)
            assertTrue(wrapped?.cause is SecurityException)

            every { env.currentService().setup() } returns Unit
            env.coreConnectFails.set(true)
            val coreFailure = env.loader.load("Official")
            assertTrue(coreFailure.isFailure)
            assertFalse(coreFailure.exceptionOrNull() is MaaResourceLoader.RemoteServiceConnectException)
        }
    }

    @Test
    fun load_retriesOnceAndRecovers_whenFirstInitCoreEnvReturnsFalse() = runBlocking {
        withEnv { env ->
            val staleCore = env.coreProcessManager.getOrNull()!!
            every { staleCore.initCoreEnv(any(), any(), any(), any()) } returns false

            assertTrue(env.loader.load("Official").isSuccess)
            assertTrue(env.loader.state.value is MaaResourceLoader.State.Ready)
            coVerify(exactly = 1) { env.coreProcessManager.restartProcess() }
            val freshCore = env.loader.loadedCoreOrNull()
            assertNotNull(freshCore)
            assertFalse(freshCore === staleCore)
        }
    }

    @Test
    fun load_retriesOnceAndRecovers_whenFirstInitCoreEnvThrowsDeadObject() = runBlocking {
        withEnv { env ->
            val staleCore = env.coreProcessManager.getOrNull()!!
            every { staleCore.initCoreEnv(any(), any(), any(), any()) } throws DeadObjectException()

            assertTrue(env.loader.load("Official").isSuccess)
            assertTrue(env.loader.state.value is MaaResourceLoader.State.Ready)
            coVerify(exactly = 1) { env.coreProcessManager.restartProcess() }
            val freshCore = env.loader.loadedCoreOrNull()
            assertNotNull(freshCore)
            assertFalse(freshCore === staleCore)
        }
    }

    @Test
    fun load_propagatesNonDeadObjectException_withoutRetryingRestart() = runBlocking {
        withEnv { env ->
            val core = env.coreProcessManager.getOrNull()!!
            every { core.initCoreEnv(any(), any(), any(), any()) } throws IllegalStateException("unexpected ipc error")

            val result = env.loader.load("Official")
            assertTrue(result.isFailure)
            assertTrue(result.exceptionOrNull() is IllegalStateException)
            coVerify(exactly = 0) { env.coreProcessManager.restartProcess() }
        }
    }

    @Test
    fun load_stopsRetryingAfterOneRestart_whenInitCoreEnvKeepsFailing() = runBlocking {
        withEnv { env ->
            val brokenCore = mockk<MaaCoreService> {
                every { asBinder() } returns mockk<IBinder>()
                every { pid() } returns 4322
                every { initCoreEnv(any(), any(), any(), any()) } returns false
            }
            val firstCore = env.coreProcessManager.getOrNull()!!
            every { firstCore.initCoreEnv(any(), any(), any(), any()) } returns false
            var boundCore: MaaCoreService? = firstCore
            every { env.coreProcessManager.getOrNull() } answers { boundCore }
            coEvery { env.coreProcessManager.restartProcess() } answers { boundCore = null }
            coEvery { env.coreProcessManager.ensureConnected(any()) } answers {
                boundCore ?: brokenCore.also { boundCore = it }
            }

            val result = env.loader.load("Official")
            assertTrue(result.isFailure)
            assertTrue(env.loader.state.value is MaaResourceLoader.State.Failed)
            coVerify(exactly = 1) { env.coreProcessManager.restartProcess() }
            verify(exactly = 1) { firstCore.initCoreEnv(any(), any(), any(), any()) }
            verify(exactly = 1) { brokenCore.initCoreEnv(any(), any(), any(), any()) }
        }
    }

    @Test
    fun prewarmCore_retriesStaleCore_andPreservesSignature() = runBlocking {
        withEnv { env ->
            env.markLegacyPurged()
            env.serviceState.value = RemoteServiceManager.ServiceState.Connecting
            val staleCore = env.coreProcessManager.getOrNull()!!
            every { staleCore.initCoreEnv(any(), any(), any(), any()) } returns false

            env.loader.prewarmCore("Official")
            assertTrue(env.loadedDirs.contains(MaaVfsPaths.BASE_ROOT))
            assertTrue(env.loader.state.value is MaaResourceLoader.State.NotLoaded)
            coVerify(exactly = 1) { env.coreProcessManager.restartProcess() }

            env.loadedDirs.clear()
            assertTrue(env.loader.load("Official").isSuccess)
            assertTrue(env.loader.state.value is MaaResourceLoader.State.Ready)
            assertTrue(env.loadedDirs.isEmpty())
            coVerify(exactly = 1) { env.coreProcessManager.restartProcess() }
            val freshCore = env.loader.loadedCoreOrNull()
            assertNotNull(freshCore)
            assertFalse(freshCore === staleCore)
            verify(exactly = 1) { freshCore!!.rebindRemoteService(any()) }
        }
    }

    @Test
    fun prewarmCore_clearsRestartingFlag_afterRetry() = runBlocking {
        withEnv { env ->
            env.markLegacyPurged()
            env.serviceState.value = RemoteServiceManager.ServiceState.Connecting
            val staleCore = env.coreProcessManager.getOrNull()!!
            every { staleCore.initCoreEnv(any(), any(), any(), any()) } returns false

            env.loader.prewarmCore("Official")

            // 须在 load() 前断言，loadLocked 的 finally 也会复位该标志
            every { env.coreProcessManager.getOrNull() } returns null
            env.loader.onCoreProcessDied()
            assertTrue(env.loader.state.value is MaaResourceLoader.State.Failed)
        }
    }

    private class Env(
        val rootDir: File,
        val loader: MaaResourceLoader,
        val coreProcessManager: MaaCoreProcessManager,
        val gamePackages: MutableStateFlow<Map<String, String>>,
        val loadedDirs: MutableList<String>,
        val hotUpdateRevision: MutableStateFlow<Int>,
        val resourceRevision: MutableStateFlow<Int>,
        val resourceReady: AtomicBoolean,
        val coreConnectFails: AtomicBoolean,
        val serviceState: MutableStateFlow<RemoteServiceManager.ServiceState>,
        val replaceService: () -> RemoteService,
        val currentService: () -> RemoteService,
    )

    private fun Env.legacyPurgeMarker() = File(rootDir, "internal_maa/.legacy_elevated_purged_v1")

    private fun Env.markLegacyPurged() {
        legacyPurgeMarker().apply { parentFile!!.mkdirs() }.writeText("1")
    }

    private suspend fun withEnv(
        appLanguage: AppSettingsManager.AppLanguage = AppSettingsManager.AppLanguage.ZH,
        gamePackages: Map<String, String> = emptyMap(),
        block: suspend (Env) -> Unit,
    ) {
        val rootDir = Files.createTempDirectory("maa-resource-loader-test").toFile()
        try {
            val syncRoot = File(rootDir, "internal/sync").apply { mkdirs() }
            val syncRes = File(syncRoot, "resource").apply { mkdirs() }
            listOf("YoStarJP", "YoStarEN").forEach {
                File(syncRes, "global/$it/resource").mkdirs()
            }

            val resourceReady = AtomicBoolean(true)
            val gamePackagesFlow = MutableStateFlow(gamePackages)
            val pathConfig = mockk<MaaPathConfig> {
                every { this@mockk.rootDir } returns rootDir.absolutePath
                every { internalMaaDir } returns File(rootDir, "internal_maa").apply { mkdirs() }
                every { debugDir } returns File(rootDir, "debug").absolutePath
                every { syncRootDir } returns syncRoot
                every { syncResourceDir } returns syncRes
                every { overridesDir } returns File(rootDir, "overrides").absolutePath
                every { gamePackageDir } returns File(rootDir, "game_package").absolutePath
                every { ensureDirectories() } returns true
                every { ensureOverridesTemplate() } returns true
            }
            val appSettings = mockk<AppSettingsManager> {
                every { debugMode } returns MutableStateFlow(false)
                every { language } returns MutableStateFlow(appLanguage)
                every { displayLanguage } returns ResourceDataManager.displayLanguageCode(appLanguage)
                every { forceFullscreenOnVirtualDisplay } returns MutableStateFlow(false)
                every { tasksOverrideEnabled } returns MutableStateFlow(false)
                every { this@mockk.gamePackages } returns gamePackagesFlow
            }
            val chainState = mockk<TaskChainState> {
                every { clientType } returns "Official"
            }
            val hotUpdateRevision = MutableStateFlow(0)
            val hotUpdate = mockk<HotUpdateGate> { every { coreRevision } returns hotUpdateRevision }
            val resourceRevision = MutableStateFlow(0)
            val fileSystem = mockk<MaaFileSystem> {
                every { revision } returns resourceRevision
                every { isReady() } answers { resourceReady.get() }
                every { overlayPackPath() } returns null
                every { readUtf8("config.json") } returns BASE_CONFIG
                every { list(match { it.startsWith("global/") }) } returns listOf(
                    MaaFileSystem.DirEntry("tasks.json", isDir = false)
                )
            }
            val loadedDirs = mutableListOf<String>()
            val coreConnectFails = AtomicBoolean(false)

            fun newCore(): MaaCoreService {
                val binder = mockk<IBinder>()
                return mockk<MaaCoreService> {
                    every { asBinder() } returns binder
                    every { pid() } returns 4321
                    every {
                        initCoreEnv(any(), any(), any(), any())
                    } returns true
                    justRun { rebindRemoteService(any()) }
                    every { LoadResource(any()) } answers {
                        loadedDirs += firstArg<String>()
                        true
                    }
                }
            }
            var activeCore: MaaCoreService? = newCore()
            val mainToken = mockk<IBinder>()
            val coreProcessManager = mockk<MaaCoreProcessManager> {
                every { mainProcessToken } returns mainToken
                every { getOrNull() } answers { activeCore }
                coEvery { ensureConnected(any()) } answers {
                    if (coreConnectFails.get()) error(":maacore connect failed")
                    activeCore ?: newCore().also { activeCore = it }
                }
                coEvery { restartProcess() } answers {
                    activeCore = null
                }
            }

            fun newService(): RemoteService = mockk<RemoteService> {
                every { asBinder() } returns mockk<IBinder>()
                every { pid() } returns 1234
                justRun { setup() }
                justRun { setForceFullscreenOnVirtualDisplay(any()) }
                every { purgeLegacyElevatedFiles(any()) } returns 0
            }
            var service = newService()

            val serviceState = MutableStateFlow<RemoteServiceManager.ServiceState>(
                RemoteServiceManager.ServiceState.Connected(service)
            )
            mockkObject(RemoteServiceManager)
            every { RemoteServiceManager.state } returns serviceState
            every { RemoteServiceManager.unbind() } answers {
                serviceState.value = RemoteServiceManager.ServiceState.Disconnected
            }
            every { RemoteServiceManager.getInstanceOrNull() } answers {
                (serviceState.value as? RemoteServiceManager.ServiceState.Connected)?.service
            }
            coEvery { RemoteServiceManager.useRemoteService<Result<Unit>>(any(), any()) } coAnswers {
                serviceState.value = RemoteServiceManager.ServiceState.Connected(service)
                secondArg<suspend (RemoteService) -> Result<Unit>>().invoke(service)
            }

            block(
                Env(
                    rootDir = rootDir,
                    loader = MaaResourceLoader(
                        pathConfig = pathConfig,
                        appSettings = appSettings,
                        chainState = chainState,
                        hotUpdate = hotUpdate,
                        fileSystem = fileSystem,
                        coreProcessManager = coreProcessManager,
                    ),
                    coreProcessManager = coreProcessManager,
                    gamePackages = gamePackagesFlow,
                    loadedDirs = loadedDirs,
                    hotUpdateRevision = hotUpdateRevision,
                    resourceRevision = resourceRevision,
                    resourceReady = resourceReady,
                    coreConnectFails = coreConnectFails,
                    serviceState = serviceState,
                    replaceService = {
                        service = newService()
                        serviceState.value = RemoteServiceManager.ServiceState.Connected(service)
                        service
                    },
                    currentService = { service },
                )
            )
        } finally {
            rootDir.deleteRecursively()
        }
    }

    private companion object {
        val BASE_CONFIG = """
            {
              "version": "1.0",
              "options": { "taskDelay": 500, "controlDelayRange": [0, 0] },
              "packageName": { "Official": "com.hypergryph.arknights", "YoStarKR": "com.YoStarKR.Arknights" },
              "connection": [ { "configName": "General" } ]
            }
        """.trimIndent()
    }
}
