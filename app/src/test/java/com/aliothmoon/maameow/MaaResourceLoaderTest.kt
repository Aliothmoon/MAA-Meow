package com.aliothmoon.maameow

import android.os.DeadObjectException
import android.os.IBinder
import com.aliothmoon.maameow.domain.service.CoreSession
import com.aliothmoon.maameow.data.core.CoreLayout
import com.aliothmoon.maameow.data.core.CoreMountPlanner
import com.aliothmoon.maameow.data.config.MaaPathConfig
import com.aliothmoon.maameow.data.preferences.AppSettingsManager
import com.aliothmoon.maameow.data.preferences.TaskChainState
import com.aliothmoon.maameow.data.resource.MaaFileSystem
import com.aliothmoon.maameow.data.resource.ResourceDataManager
import com.aliothmoon.maameow.domain.models.ClientResourceProfile
import com.aliothmoon.maameow.domain.models.WorkerExit
import com.aliothmoon.maameow.domain.models.WorkerStartException
import com.aliothmoon.maameow.domain.service.HotUpdateGate
import com.aliothmoon.maameow.domain.service.MaaResourceLoader
import com.aliothmoon.maameow.domain.service.MaaVfsPaths
import com.aliothmoon.maameow.manager.RemoteServiceManager
import com.aliothmoon.maameow.utils.JsonUtils
import io.mockk.Runs
import io.mockk.andThenJust
import io.mockk.clearMocks
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.coVerifyOrder
import io.mockk.every
import io.mockk.just
import io.mockk.justRun
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.unmockkObject
import io.mockk.verify
import io.mockk.verifyOrder
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.AfterClass
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.BeforeClass
import org.junit.Test
import java.io.File
import java.nio.file.Files
import java.util.concurrent.atomic.AtomicBoolean

class MaaResourceLoaderTest {

    @Test
    fun ensureLoaded_reloads_afterHotUpdateCommitted() = runBlocking {
        withEnv { env ->
            assertTrue(env.loader.load("Official").isSuccess)
            env.loadedDirs.clear()
            assertTrue(env.loader.ensureLoaded("Official").isSuccess)
            assertTrue(env.loadedDirs.isEmpty())

            env.hotUpdateRevision.value++
            assertTrue(env.loader.ensureLoaded("Official").isSuccess)
            // 只换热更节点，从第 1 层重跑，不重启 worker
            assertEquals(MaaVfsPaths.BASE_ROOT, env.loadedDirs.first())
            assertTrue(env.loadedDirs.contains(MaaVfsPaths.HOT_UPDATE_ROOT))
            coVerify(exactly = 0) { env.coreSession.restartProcess() }
            val core = env.coreSession.getOrNull()!!
            verify(exactly = 1) { core.mountLayers(match { it.contentEquals(arrayOf(MaaVfsPaths.HOT_UPDATE_ROOT)) }, any()) }
            verify(exactly = 0) { RemoteServiceManager.unbind(any()) }
        }
    }

    @Test
    fun hotUpdateReload_fallsBackToRestart_whenWorkerRefusesMount() = runBlocking {
        withEnv { env ->
            assertTrue(env.loader.load("Official").isSuccess)
            val core = env.coreSession.getOrNull()!!
            // 任务运行中 worker 拒绝挂载
            every { core.mountLayers(match { it.isNotEmpty() }, any()) } returns false

            env.hotUpdateRevision.value++
            assertTrue(env.loader.ensureLoaded("Official").isSuccess)
            coVerify(exactly = 1) { env.coreSession.restartProcess() }
            assertTrue(env.loader.state.value is MaaResourceLoader.State.Ready)
        }
    }

    @Test
    fun profileChangeWithHotUpdate_stillRestarts() = runBlocking {
        withEnv { env ->
            assertTrue(env.loader.load("Official").isSuccess)
            env.hotUpdateRevision.value++
            assertTrue(env.loader.load("YoStarJP").isSuccess)
            coVerify(exactly = 1) { env.coreSession.restartProcess() }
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
    fun environmentUnsupported_failsPermanently_withoutRelaunchingWorker() = runBlocking {
        withEnv { env ->
            val unsupported = WorkerStartException(
                WorkerExit(signaled = false, value = WorkerExit.EXIT_HOOK_UNSUPPORTED, reason = 0), "hooks"
            )
            coEvery { env.coreSession.ensureConnected() } throws unsupported

            assertSame(unsupported, env.loader.load("Official").exceptionOrNull())
            assertTrue((env.loader.state.value as MaaResourceLoader.State.Failed).permanent)
            assertSame(unsupported, env.loader.ensureLoaded("Official").exceptionOrNull())
            coVerify(exactly = 1) { env.coreSession.ensureConnected() }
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
    fun load_usesVfsPaths_only() = runBlocking {
        withEnv { env ->
            assertTrue(env.loader.load("Official").isSuccess)
            assertEquals(MaaVfsPaths.BASE_ROOT, env.loadedDirs.first())
            assertTrue(env.loadedDirs.contains(MaaVfsPaths.HOT_UPDATE_ROOT))
            assertTrue(env.loadedDirs.all { MaaVfsPaths.isVfsPath(it) })
        }
    }

    @Test
    fun load_mountsTableAndSetsVirtualUserDir_beforeLoadingLayers() = runBlocking {
        withEnv { env ->
            assertTrue(env.loader.load("Official").isSuccess)
            val core = env.coreSession.getOrNull()!!
            verifyOrder {
                core.mountLayers(any(), any())
                core.SetUserDir(MaaVfsPaths.USER_DIR)
                core.LoadResource(MaaVfsPaths.BASE_ROOT)
            }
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
            assertEquals(MaaVfsPaths.GAME_PACKAGE_ROOT, env.loadedDirs[1])
        }
    }

    @Test
    fun load_skipsAndClearsGamePackageLayer_whenNotCustomized() = runBlocking {
        withEnv { env ->
            assertTrue(env.loader.load("Official").isSuccess)
            assertTrue(env.loadedDirs.none { it.contains("game_package") })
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
    fun loadedCoreOrNull_rejectsFreshCoreThatNeverLoadedResources() = runBlocking {
        withEnv { env ->
            assertTrue(env.loader.load("Official").isSuccess)
            assertNotNull(env.loader.loadedCoreOrNull())

            env.coreSession.restartProcess()
            env.coreSession.ensureConnected()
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
            assertEquals(MaaVfsPaths.GAME_PACKAGE_ROOT, env.loadedDirs[1])
            coVerify(exactly = 1) { env.coreSession.restartProcess() }

            env.loadedDirs.clear()
            assertTrue(env.loader.ensureLoaded("Official").isSuccess)
            assertTrue(env.loadedDirs.isEmpty())
        }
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
            coVerify(exactly = 0) { env.coreSession.restartProcess() }

            assertTrue(env.loader.load("Official").isSuccess)
            coVerify(exactly = 1) { env.coreSession.restartProcess() }
            verify(exactly = 0) { RemoteServiceManager.unbind(any()) }
        }
    }

    @Test
    fun load_keepsCoreProcess_whenSwitchingBetweenBaseOnlyClients() = runBlocking {
        withEnv { env ->
            assertTrue(env.loader.load("Official").isSuccess)
            assertTrue(env.loader.load("Bilibili").isSuccess)
            assertTrue(env.loader.load("Official").isSuccess)
            coVerify(exactly = 0) { env.coreSession.restartProcess() }
        }
    }

    @Test
    fun load_dropsGlobalOverride_afterSwitchingBackToOfficial() = runBlocking {
        withEnv { env ->
            val jpSyncDir = MaaVfsPaths.hotUpdateGlobalRoot("YoStarJP")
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
            coVerify(exactly = 2) { env.coreSession.restartProcess() }
        }
    }

    @Test
    fun ensureLoaded_reloads_whenRequestedClientDiffersFromLoadedOne() = runBlocking {
        withEnv { env ->
            assertTrue(env.loader.load("YoStarJP").isSuccess)
            assertTrue(env.loader.state.value is MaaResourceLoader.State.Ready)

            assertTrue(env.loader.ensureLoaded("Official").isSuccess)
            coVerify(exactly = 1) { env.coreSession.restartProcess() }

            env.loadedDirs.clear()
            assertTrue(env.loader.ensureLoaded("Bilibili").isSuccess)
            coVerify(exactly = 1) { env.coreSession.restartProcess() }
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
            coVerify(exactly = 0) { env.coreSession.restartProcess() }
        }
    }

    @Test
    fun load_restartsAgain_whenRestartWasCancelledBeforeStoppingOldWorker() = runBlocking {
        withEnv { env ->
            assertTrue(env.loader.load("YoStarJP").isSuccess)
            coEvery { env.coreSession.restartProcess() } throws CancellationException("cancelled") andThenJust Runs
            runCatching { env.loader.load("Official") }

            assertTrue(env.loader.load("Official").isSuccess)
            coVerify(exactly = 2) { env.coreSession.restartProcess() }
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
            coVerify(exactly = 1) { env.coreSession.restartProcess() }
        }
    }

    @Test
    fun invalidate_keepsLoadedClient_soProfileSwitchStillRestarts() = runBlocking {
        withEnv { env ->
            assertTrue(env.loader.load("YoStarJP").isSuccess)

            env.loader.invalidate()
            assertTrue(env.loader.state.value is MaaResourceLoader.State.NotLoaded)

            assertTrue(env.loader.load("Official").isSuccess)
            coVerify(exactly = 1) { env.coreSession.restartProcess() }
        }
    }

    @Test
    fun invalidate_restartsCoreForCleanTaskData_whenReloading() = runBlocking {
        withEnv { env ->
            assertTrue(env.loader.load("YoStarJP").isSuccess)
            env.loader.invalidate()

            env.loadedDirs.clear()
            assertTrue(env.loader.load("YoStarJP").isSuccess)
            coVerify(exactly = 1) { env.coreSession.restartProcess() }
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
            coVerify(exactly = 1) { env.coreSession.restartProcess() }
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
            coVerify(exactly = 1) { env.coreSession.restartProcess() }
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
            coVerify(exactly = 1) { env.coreSession.restartProcess() }

            env.loader.onRemoteServiceDisconnected()
            assertTrue(env.loader.load("Official").isSuccess)
            coVerify(exactly = 2) { env.coreSession.restartProcess() }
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
            val staleCore = env.coreSession.getOrNull()!!
            every { staleCore.mountLayers(any(), any()) } returns false

            assertTrue(env.loader.load("Official").isSuccess)
            assertTrue(env.loader.state.value is MaaResourceLoader.State.Ready)
            coVerify(exactly = 1) { env.coreSession.restartProcess() }
            val freshCore = env.loader.loadedCoreOrNull()
            assertNotNull(freshCore)
            assertFalse(freshCore === staleCore)
        }
    }

    @Test
    fun load_retriesOnceAndRecovers_whenFirstInitCoreEnvThrowsDeadObject() = runBlocking {
        withEnv { env ->
            val staleCore = env.coreSession.getOrNull()!!
            every { staleCore.mountLayers(any(), any()) } throws DeadObjectException()

            assertTrue(env.loader.load("Official").isSuccess)
            assertTrue(env.loader.state.value is MaaResourceLoader.State.Ready)
            coVerify(exactly = 1) { env.coreSession.restartProcess() }
            val freshCore = env.loader.loadedCoreOrNull()
            assertNotNull(freshCore)
            assertFalse(freshCore === staleCore)
        }
    }

    @Test
    fun load_fallsBackToLocalOutputs_whenOutputFdsRejectedButElevatedAlive() = runBlocking {
        withEnv { env ->
            env.elevatedAlive.set(true)
            val core = env.coreSession.getOrNull()!!
            var calls = 0
            every { core.mountLayers(any(), any()) } answers {
                if (calls++ == 0) throw DeadObjectException()
                true
            }

            assertTrue(env.loader.load("Official").isSuccess)
            assertTrue(env.localOutputs())
            verify(exactly = 1) { env.coreSession.attachLocalCoreLog() }
            coVerify(exactly = 0) { env.coreSession.restartProcess() }
            assertTrue(env.loader.loadedCoreOrNull() === core)
        }
    }

    @Test
    fun load_attachesLocalCoreLog_whenAppCoreLogRingUnavailable() = runBlocking {
        withEnv(hasCoreLog = false) { env ->
            assertTrue(env.loader.load("Official").isSuccess)
            assertFalse(env.localOutputs())
            verify(exactly = 1) { env.coreSession.attachLocalCoreLog() }
        }
    }

    @Test
    fun load_usesLocalOutputs_whenFixedOutputsUnavailable() = runBlocking {
        withEnv(hasFixedOutputs = false) { env ->
            assertTrue(env.loader.load("Official").isSuccess)
            assertTrue(env.localOutputs())
            verify(exactly = 1) { env.coreSession.attachLocalCoreLog() }
        }
    }

    @Test
    fun load_keepsLocalOutputs_whenMainMountReturnsFalse() = runBlocking {
        withEnv { env ->
            env.coreSession.localOutputs = true
            clearMocks(env.coreSession, answers = false, recordedCalls = true, childMocks = false, verificationMarks = true, exclusionRules = false)
            val core = env.coreSession.getOrNull()!!
            every { core.mountLayers(any(), any()) } returns false
            // 重启重试拿到的还是同一个挂不上的 worker
            coEvery { env.coreSession.restartProcess() } just Runs

            env.loader.load("Official")

            verify(exactly = 0) { env.coreSession.localOutputs = false }
            assertTrue(env.localOutputs())
        }
    }

    @Test
    fun load_keepsOutputMode_whenFallbackMountFails() = runBlocking {
        withEnv { env ->
            env.elevatedAlive.set(true)
            val core = env.coreSession.getOrNull()!!
            var calls = 0
            every { core.mountLayers(any(), any()) } answers {
                if (calls++ == 0) throw DeadObjectException()
                false
            }

            env.loader.load("Official")

            verify(exactly = 0) { env.coreSession.localOutputs = true }
            verify(exactly = 0) { env.coreSession.attachLocalCoreLog() }
        }
    }

    @Test
    fun load_propagatesNonDeadObjectException_withoutRetryingRestart() = runBlocking {
        withEnv { env ->
            val core = env.coreSession.getOrNull()!!
            every { core.mountLayers(any(), any()) } throws IllegalStateException("unexpected ipc error")

            val result = env.loader.load("Official")
            assertTrue(result.isFailure)
            assertTrue(result.exceptionOrNull() is IllegalStateException)
            coVerify(exactly = 0) { env.coreSession.restartProcess() }
        }
    }

    @Test
    fun load_stopsRetryingAfterOneRestart_whenInitCoreEnvKeepsFailing() = runBlocking {
        withEnv { env ->
            val brokenCore = mockk<MaaCoreService> {
                every { asBinder() } returns mockk<IBinder>()
                every { pid() } returns 4322
                every { mountLayers(any(), any()) } returns false
                justRun { setLogMinPriority(any()) }
            }
            val firstCore = env.coreSession.getOrNull()!!
            every { firstCore.mountLayers(any(), any()) } returns false
            var boundCore: MaaCoreService? = firstCore
            every { env.coreSession.getOrNull() } answers { boundCore }
            coEvery { env.coreSession.restartProcess() } answers { boundCore = null }
            coEvery { env.coreSession.ensureConnected() } answers {
                boundCore ?: brokenCore.also { boundCore = it }
            }

            val result = env.loader.load("Official")
            assertTrue(result.isFailure)
            assertTrue(env.loader.state.value is MaaResourceLoader.State.Failed)
            coVerify(exactly = 1) { env.coreSession.restartProcess() }
            verify(exactly = 1) { firstCore.mountLayers(any(), any()) }
            verify(exactly = 1) { brokenCore.mountLayers(any(), any()) }
        }
    }

    @Test
    fun ensureLoaded_doesNotWaitForever_afterLoadCallerWasCancelled() = runBlocking {
        withEnv { env ->
            val gate = CompletableDeferred<Unit>()
            coEvery { RemoteServiceManager.useRemoteService<Result<Unit>>(any(), any(), any()) } coAnswers {
                gate.await()
                thirdArg<suspend (RemoteService) -> Result<Unit>>().invoke(env.currentService())
            }
            val caller = launch(Dispatchers.Default) { env.loader.load("Official") }
            withTimeout(2_000) { env.loader.state.first { it is MaaResourceLoader.State.Loading } }
            caller.cancelAndJoin()

            assertTrue(env.loader.state.value is MaaResourceLoader.State.NotLoaded)
            gate.complete(Unit)
            assertTrue(withTimeout(2_000) { env.loader.ensureLoaded("Official") }.isSuccess)
        }
    }

    private class Env(
        val loader: MaaResourceLoader,
        val coreSession: CoreSession,
        val gamePackages: MutableStateFlow<Map<String, String>>,
        val loadedDirs: MutableList<String>,
        val hotUpdateRevision: MutableStateFlow<Int>,
        val resourceRevision: MutableStateFlow<Int>,
        val resourceReady: AtomicBoolean,
        val coreConnectFails: AtomicBoolean,
        /** 提权进程还活着：挂载失败时据此判断是输出 fd 被拒还是进程死了 */
        val elevatedAlive: AtomicBoolean,
        val localOutputs: () -> Boolean,
        val serviceState: MutableStateFlow<RemoteServiceManager.ServiceState>,
        val replaceService: () -> RemoteService,
        val currentService: () -> RemoteService,
    )

    private suspend fun withEnv(
        appLanguage: AppSettingsManager.AppLanguage = AppSettingsManager.AppLanguage.ZH,
        gamePackages: Map<String, String> = emptyMap(),
        hasCoreLog: Boolean = true,
        hasFixedOutputs: Boolean = true,
        block: suspend (Env) -> Unit,
    ) {
        val resourceReady = AtomicBoolean(true)
        val gamePackagesFlow = MutableStateFlow(gamePackages)
        val pathConfig = mockk<MaaPathConfig> {
            every { this@mockk.rootDir } returns tempRoot.absolutePath
            every { internalMaaDir } returns File(tempRoot, "internal_maa").apply { mkdirs() }
            every { debugDir } returns File(tempRoot, "debug").absolutePath
            every { syncRootDir } returns syncRoot
            every { syncResourceDir } returns syncRes
            every { overridesDir } returns File(tempRoot, "overrides").absolutePath
            every { gamePackageDir } returns File(tempRoot, "game_package").absolutePath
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
                    mountLayers(any(), any())
                } returns true
                every { SetUserDir(any()) } returns true
                justRun { setLogMinPriority(any()) }
                every { LoadResource(any()) } answers {
                    loadedDirs += firstArg<String>()
                    true
                }
            }
        }
        var activeCore: MaaCoreService? = newCore()
        var localOutputs = false
        val coreSession = mockk<CoreSession> {
            every { getOrNull() } answers { activeCore }
            every { this@mockk.localOutputs } answers { localOutputs }
            every { this@mockk.localOutputs = any() } answers { localOutputs = firstArg() }
            justRun { attachLocalCoreLog() }
            coEvery { ensureConnected() } answers {
                if (coreConnectFails.get()) error("worker connect failed")
                activeCore ?: newCore().also { activeCore = it }
            }
            coEvery { restartProcess() } answers {
                activeCore = null
            }
        }

        fun plan(client: String, packages: Map<String, String>, overrides: Boolean): CoreMountPlanner.Plan {
            val global = client.takeIf { ClientResourceProfile.of(it).isNotEmpty() }
            return CoreMountPlanner.Plan(
                emptyList(),
                CoreLayout.layers(
                    globalClient = global,
                    hasGamePackage = packages.isNotEmpty(),
                    hotUpdateFiles = CoreLayout.listFiles(syncRes),
                    hasGlobalBase = global != null,
                    hasOverrides = overrides,
                ),
                hasCoreLog = hasCoreLog,
                hasFixedOutputs = hasFixedOutputs,
            )
        }
        val mountPlanner = mockk<CoreMountPlanner> {
            every { build(any(), any(), any()) } answers { plan(firstArg(), secondArg(), thirdArg()) }
            every { buildHotUpdate(any(), any(), any()) } answers { plan(firstArg(), secondArg(), thirdArg()) }
        }

        val elevatedAlive = AtomicBoolean(false)
        fun newService(): RemoteService = mockk<RemoteService> {
            every { asBinder() } returns mockk<IBinder> { every { pingBinder() } answers { elevatedAlive.get() } }
            every { pid() } returns 1234
            justRun { setup() }
            justRun { setForceFullscreenOnVirtualDisplay(any()) }
        }
        var service = newService()

        val serviceState = MutableStateFlow<RemoteServiceManager.ServiceState>(
            RemoteServiceManager.ServiceState.Connected(service)
        )
        clearMocks(RemoteServiceManager)
        every { RemoteServiceManager.state } returns serviceState
        every { RemoteServiceManager.unbind(any()) } answers {
            serviceState.value = RemoteServiceManager.ServiceState.Disconnected
        }
        every { RemoteServiceManager.getInstanceOrNull() } answers {
            (serviceState.value as? RemoteServiceManager.ServiceState.Connected)?.service
        }
        coEvery { RemoteServiceManager.useRemoteService<Result<Unit>>(any(), any(), any()) } coAnswers {
            serviceState.value = RemoteServiceManager.ServiceState.Connected(service)
            thirdArg<suspend (RemoteService) -> Result<Unit>>().invoke(service)
        }

        block(
            Env(
                loader = MaaResourceLoader(
                    pathConfig = pathConfig,
                    appSettings = appSettings,
                    chainState = chainState,
                    hotUpdate = hotUpdate,
                    fileSystem = fileSystem,
                    coreSession = coreSession,
                    mountPlanner = mountPlanner,
                ),
                coreSession = coreSession,
                gamePackages = gamePackagesFlow,
                loadedDirs = loadedDirs,
                hotUpdateRevision = hotUpdateRevision,
                resourceRevision = resourceRevision,
                resourceReady = resourceReady,
                coreConnectFails = coreConnectFails,
                elevatedAlive = elevatedAlive,
                localOutputs = { localOutputs },
                serviceState = serviceState,
                replaceService = {
                    service = newService()
                    serviceState.value = RemoteServiceManager.ServiceState.Connected(service)
                    service
                },
                currentService = { service },
            )
        )
    }

    companion object {
        private lateinit var tempRoot: File
        private lateinit var syncRoot: File
        private lateinit var syncRes: File

        // 桩与只读资源树整类建一次，withEnv 里清桩
        @JvmStatic
        @BeforeClass
        fun setUpClass() {
            mockkObject(RemoteServiceManager)
            tempRoot = Files.createTempDirectory("maa-resource-loader-test").toFile()
            syncRoot = File(tempRoot, "internal/sync")
            syncRes = File(syncRoot, "resource")
            File(syncRes, "tasks/tasks.json").apply { parentFile!!.mkdirs() }.writeText("{}")
            listOf("YoStarJP", "YoStarEN").forEach {
                File(syncRes, "global/$it/resource/tasks/tasks.json").apply { parentFile!!.mkdirs() }.writeText("{}")
            }
        }

        @JvmStatic
        @AfterClass
        fun tearDownClass() {
            unmockkObject(RemoteServiceManager)
            tempRoot.deleteRecursively()
        }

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
