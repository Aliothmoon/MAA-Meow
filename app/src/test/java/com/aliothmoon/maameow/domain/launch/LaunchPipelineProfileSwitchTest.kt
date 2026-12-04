package com.aliothmoon.maameow.domain.launch

import android.content.Intent
import com.aliothmoon.maameow.R
import com.aliothmoon.maameow.data.model.TaskChainNode
import com.aliothmoon.maameow.data.model.TaskParamProvider
import com.aliothmoon.maameow.data.model.TaskProfile
import com.aliothmoon.maameow.data.model.WakeUpConfig
import com.aliothmoon.maameow.data.preferences.AppSettingsManager
import com.aliothmoon.maameow.data.preferences.TaskChainState
import com.aliothmoon.maameow.domain.models.RunMode
import com.aliothmoon.maameow.domain.service.MaaCompositionService
import com.aliothmoon.maameow.domain.service.MaaNotificationCenter
import com.aliothmoon.maameow.domain.service.ScreenPowerController
import com.aliothmoon.maameow.domain.service.ScreenSaverController
import com.aliothmoon.maameow.domain.service.TaskEndRegistry
import com.aliothmoon.maameow.domain.service.UnlockGestureReader
import com.aliothmoon.maameow.domain.service.WakeCredentialSource
import com.aliothmoon.maameow.domain.service.WakeUnlockEngine
import com.aliothmoon.maameow.domain.state.MaaExecutionState
import com.aliothmoon.maameow.schedule.data.ScheduleStrategyRepository
import com.aliothmoon.maameow.schedule.model.ExecutionResult
import com.aliothmoon.maameow.schedule.service.ScheduleTriggerLogger
import com.aliothmoon.maameow.utils.i18n.UiText
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.just
import io.mockk.mockk
import io.mockk.runs
import io.mockk.verify
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 独立于 [LaunchPipelineTest] 的回归用例：
 * 1) 跨服切配置时先完成 prepareResources 再唤醒解锁，避免撞上旧 binder 销毁
 *    （TODO(maacore-worker): 合并独立 worker 架构并移除 LaunchPipeline 里的 prepareResources 后，同步删掉对应顺序用例）；
 * 2) 锁屏态下唤醒遇 IPC_FAILED 落盘 FAILED_START 而非误报 SKIPPED_LOCKED（合并后保留）。
 */
class LaunchPipelineProfileSwitchTest {

    private lateinit var scope: CoroutineScope
    private lateinit var settings: AppSettingsManager
    private lateinit var wake: WakeUnlockEngine
    private lateinit var gestures: UnlockGestureReader
    private lateinit var chainState: TaskChainState
    private lateinit var composition: MaaCompositionService
    private lateinit var logger: ScheduleTriggerLogger
    private lateinit var logSession: ScheduleTriggerLogger.Session
    private lateinit var repository: ScheduleStrategyRepository
    private lateinit var startTaskChain: StartTaskChainUseCase
    private lateinit var screenSaver: ScreenSaverController
    private lateinit var taskEndRegistry: TaskEndRegistry
    private lateinit var notificationCenter: MaaNotificationCenter

    private val runMode = MutableStateFlow(RunMode.BACKGROUND)
    private val unlockType = MutableStateFlow("pin")
    private val wakeCred = MutableStateFlow("1234")
    private val closeAppOnTaskEnd = MutableStateFlow(false)
    private val blacklist = MutableStateFlow<Set<String>>(emptySet())
    private val compositionState = MutableStateFlow(MaaExecutionState.IDLE)
    private val profileId = MutableStateFlow("profile-cn")
    private val isLoaded = MutableStateFlow(true)
    private val cnChain = listOf(TaskChainNode(name = "StartUp", enabled = true, config = WakeUpConfig(clientType = "Official")))
    private val jpChain = listOf(TaskChainNode(name = "StartUp", enabled = true, config = WakeUpConfig(clientType = "YoStarJP")))
    private val chain = MutableStateFlow(cnChain)
    private val profiles = MutableStateFlow(
        listOf(
            TaskProfile(id = "profile-cn", name = "官服", chain = cnChain),
            TaskProfile(id = "profile-jp", name = "日服", chain = jpChain),
        ),
    )

    private val keyguardLocked = AtomicBoolean(true)
    private val deviceLocked = AtomicBoolean(true)
    private val screenInteractive = AtomicBoolean(false)
    private val recorded = CopyOnWriteArrayList<ExecutionResult>()

    private val screenPower = object : ScreenPowerController {
        override val poweredOff: ScreenPowerController.Origin? = null
        override fun powerOff(origin: ScreenPowerController.Origin): Boolean = true
    }

    private val instantCountdown = object : CountdownUI {
        override suspend fun await(
            request: LaunchRequest,
            onTick: (remainingSeconds: Int) -> Unit,
            shouldAbort: () -> Boolean,
        ): Boolean = false
    }

    @Before
    fun setUp() {
        scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        recorded.clear()
        profileId.value = "profile-cn"
        chain.value = cnChain
        keyguardLocked.set(true)
        deviceLocked.set(true)
        screenInteractive.set(false)

        settings = mockk(relaxed = true) {
            every { runMode } returns this@LaunchPipelineProfileSwitchTest.runMode
            every { closeAppOnTaskEnd } returns this@LaunchPipelineProfileSwitchTest.closeAppOnTaskEnd
            every { wakeCredential } returns wakeCred
            every { wakeUnlockType } returns unlockType
            every { scheduleAppBlacklist } returns blacklist
        }
        wake = mockk(relaxed = true)
        coEvery { wake.wakeAndLaunch(any(), any()) } returns WakeUnlockEngine.WakeLaunch(
            result = WakeUnlockEngine.WakeResult.OK,
            uiLaunched = true,
        )
        gestures = mockk(relaxed = true)
        coEvery { gestures.readJson() } returns ""
        screenSaver = mockk(relaxed = true) {
            every { isShowing() } returns false
            coEvery { show() } returns true
        }
        chainState = mockk(relaxed = true) {
            every { isLoaded } returns this@LaunchPipelineProfileSwitchTest.isLoaded
            every { profileId } returns this@LaunchPipelineProfileSwitchTest.profileId
            every { chain } returns this@LaunchPipelineProfileSwitchTest.chain
            every { profiles } returns this@LaunchPipelineProfileSwitchTest.profiles
            coEvery { switchProfile(any()) } coAnswers {
                val targetId = firstArg<String>()
                val target = this@LaunchPipelineProfileSwitchTest.profiles.value.find { it.id == targetId }
                if (target != null) {
                    this@LaunchPipelineProfileSwitchTest.chain.value = target.chain
                    this@LaunchPipelineProfileSwitchTest.profileId.value = targetId
                }
            }
        }
        composition = mockk(relaxed = true) {
            every { state } returns compositionState
            coEvery { prepareResources(any()) } just runs
        }
        taskEndRegistry = TaskEndRegistry(composition, scope).apply { start() }
        logSession = mockk(relaxed = true) {
            every { append(any()) } just runs
            every { end(any(), any(), any()) } just runs
        }
        logger = mockk(relaxed = true) {
            every { open(any(), any(), any(), any()) } returns logSession
            every { resolveMessage(any()) } answers { firstArg<UiText?>()?.toString() }
        }
        repository = mockk(relaxed = true)
        coEvery { repository.recordExecutionResult(any(), any(), any(), any()) } coAnswers {
            recorded.add(secondArg())
        }
        notificationCenter = mockk(relaxed = true)
        startTaskChain = mockk(relaxed = true)
        coEvery {
            startTaskChain.invoke(
                chain = any(),
                profileRunDurationLimitMinutes = any(),
                context = any(),
                scheduleLabel = any(),
            )
        } returns StartTaskChainUseCase.Result.Success
    }

    @After
    fun tearDown() {
        scope.cancel()
    }

    private fun pipeline(): LaunchPipeline = LaunchPipeline(
        scope = scope,
        mutex = LaunchMutex(),
        appSettingsManager = settings,
        wakeUnlockEngine = wake,
        waker = ScheduleWaker(
            engine = wake,
            credentials = WakeCredentialSource(settings, gestures),
            screenSaver = screenSaver,
            keyguardLocked = { keyguardLocked.get() },
            deviceLocked = { deviceLocked.get() },
            showIntent = { mockk<Intent>(relaxed = true) },
        ),
        chainState = chainState,
        compositionService = composition,
        triggerLogger = logger,
        scheduleRepository = repository,
        startTaskChain = startTaskChain,
        countdownUI = instantCountdown,
        screenSaver = screenSaver,
        screenPower = screenPower,
        taskEndRegistry = taskEndRegistry,
        notificationCenter = notificationCenter,
        keyguardLocked = { keyguardLocked.get() },
        screenInteractive = { screenInteractive.get() },
        remoteAccessBlocker = { null },
        foregroundPackages = { null },
        appLabel = { it },
        terminateApp = {},
    )

    private fun scheduleRequest(profileId: String = "profile-jp") = LaunchRequest(
        requestId = "req-$profileId",
        source = LaunchSource.Schedule,
        profileId = profileId,
        displayName = "日服",
        scheduledTimeMs = 1_000L,
        strategyId = "strategy-1",
        countdownSeconds = 1,
    )

    @Test
    fun scheduleProfileSwitch_preparesResourcesBeforeWake() = runBlocking<Unit> {
        val events = CopyOnWriteArrayList<String>()
        val prepareEntered = CompletableDeferred<Unit>()
        val allowPrepareFinish = CompletableDeferred<Unit>()

        coEvery { chainState.switchProfile("profile-jp") } coAnswers {
            events.add("switchProfile")
            chain.value = jpChain
            profileId.value = "profile-jp"
        }
        coEvery { composition.prepareResources("YoStarJP") } coAnswers {
            events.add("prepareResources:start")
            prepareEntered.complete(Unit)
            allowPrepareFinish.await()
            events.add("prepareResources:end")
        }
        coEvery { wake.wakeAndLaunch(any(), any()) } coAnswers {
            events.add("wakeAndLaunch")
            WakeUnlockEngine.WakeLaunch(WakeUnlockEngine.WakeResult.OK, uiLaunched = true)
        }

        val job = pipeline().execute(scheduleRequest("profile-jp"))
        prepareEntered.await()
        // prepareResources 尚未完成前，绝不能发起 wakeAndLaunch
        assertEquals(listOf("switchProfile", "prepareResources:start"), events.toList())

        scope.launch { allowPrepareFinish.complete(Unit) }
        job.join()

        assertEquals(
            listOf("switchProfile", "prepareResources:start", "prepareResources:end", "wakeAndLaunch"),
            events.toList(),
        )
        assertEquals(listOf(ExecutionResult.STARTED), recorded.toList())
    }

    @Test
    fun scheduleWakeIpcFailed_whileLocked_recordsFailedStartNotSkippedLocked() = runBlocking<Unit> {
        profileId.value = "profile-jp"
        chain.value = jpChain
        coEvery { wake.wakeAndLaunch(any(), any()) } returns WakeUnlockEngine.WakeLaunch(
            result = WakeUnlockEngine.WakeResult.IPC_FAILED,
            uiLaunched = false,
        )

        pipeline().execute(scheduleRequest("profile-jp")).join()

        assertEquals(listOf(ExecutionResult.FAILED_START), recorded.toList())
        verify {
            logSession.end(
                ExecutionResult.FAILED_START,
                match { it is UiText.Resource && it.resId == R.string.schedule_log_backend_ipc_failed },
                match { it.result == "ipc_failed" },
            )
        }
    }

    @Test
    fun scheduleWithoutWakeUpConfig_skipsPrepareResourcesBeforeWake() = runBlocking<Unit> {
        val sideOnlyChain = listOf(
            TaskChainNode(name = "SideOnly", enabled = true, config = mockk<TaskParamProvider>(relaxed = true)),
        )
        profileId.value = "profile-side"
        chain.value = sideOnlyChain

        pipeline().execute(scheduleRequest("profile-side")).join()

        coVerify(exactly = 0) { composition.prepareResources(any()) }
        assertEquals(listOf(ExecutionResult.STARTED), recorded.toList())
    }
}
