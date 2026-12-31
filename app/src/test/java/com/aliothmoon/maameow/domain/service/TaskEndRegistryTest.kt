package com.aliothmoon.maameow.domain.service

import com.aliothmoon.maameow.domain.state.MaaExecutionState
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test
import java.util.concurrent.CopyOnWriteArrayList

/**
 * 状态边沿 → [TaskEndRegistry.Reason] 的映射，重点是手动停止与回调侧中止的区分
 */
class TaskEndRegistryTest {

    // 虚拟时钟：drive() 里给 StateFlow 留的窗口不再真睡
    private val dispatcher = StandardTestDispatcher()
    private lateinit var scope: CoroutineScope
    private lateinit var composition: MaaCompositionService
    private lateinit var registry: TaskEndRegistry

    private val state = MutableStateFlow(MaaExecutionState.IDLE)

    @Volatile
    private var stopOrigin = MaaCompositionService.StopOrigin.USER
    private val emitted = CopyOnWriteArrayList<TaskEndRegistry.Reason>()
    private val pendingSeen = CopyOnWriteArrayList<TaskEndRegistry.Reason>()

    @Before
    fun setUp() {
        scope = CoroutineScope(SupervisorJob() + dispatcher)
        state.value = MaaExecutionState.IDLE
        stopOrigin = MaaCompositionService.StopOrigin.USER
        emitted.clear()
        pendingSeen.clear()
        composition = mockk(relaxed = true) {
            every { state } returns this@TaskEndRegistryTest.state
            every { lastStopOrigin } answers { stopOrigin }
        }
        registry = TaskEndRegistry(composition, scope).apply { start() }
        scope.launch { registry.taskEnded.collect { emitted.add(it) } }
    }

    @After
    fun tearDown() {
        scope.cancel()
    }

    /** StateFlow 合并，赋值间须留窗口 */
    private suspend fun drive(vararg states: MaaExecutionState) {
        for (s in states) {
            delay(150)
            state.value = s
        }
        delay(300)
    }

    @Test
    fun runningToIdle_isNatural() = runTest(dispatcher) {
        registry.armOnce { pendingSeen.add(it) }
        drive(MaaExecutionState.STARTING, MaaExecutionState.RUNNING, MaaExecutionState.IDLE)
        assertEquals(listOf(TaskEndRegistry.Reason.NATURAL), emitted)
        assertEquals(listOf(TaskEndRegistry.Reason.NATURAL), pendingSeen)
    }

    @Test
    fun runningToError_isNatural() = runTest(dispatcher) {
        drive(MaaExecutionState.RUNNING, MaaExecutionState.ERROR)
        assertEquals(listOf(TaskEndRegistry.Reason.NATURAL), emitted)
    }

    @Test
    fun userStop_isManual() = runTest(dispatcher) {
        drive(MaaExecutionState.RUNNING)
        // 运行中登记，避免 IDLE 下的补跑
        registry.armOnce { pendingSeen.add(it) }
        stopOrigin = MaaCompositionService.StopOrigin.USER
        drive(MaaExecutionState.STOPPING, MaaExecutionState.IDLE)
        assertEquals(listOf(TaskEndRegistry.Reason.MANUAL), emitted)
        assertEquals(listOf(TaskEndRegistry.Reason.MANUAL), pendingSeen)
    }

    @Test
    fun callbackStop_isAborted() = runTest(dispatcher) {
        drive(MaaExecutionState.RUNNING)
        // 运行中登记，避免 IDLE 下的补跑
        registry.armOnce { pendingSeen.add(it) }
        stopOrigin = MaaCompositionService.StopOrigin.CALLBACK
        drive(MaaExecutionState.STOPPING, MaaExecutionState.IDLE)
        assertEquals(listOf(TaskEndRegistry.Reason.ABORTED), emitted)
        assertEquals(listOf(TaskEndRegistry.Reason.ABORTED), pendingSeen)
    }

    @Test
    fun callbackStopToError_isAborted() = runTest(dispatcher) {
        drive(MaaExecutionState.RUNNING)
        stopOrigin = MaaCompositionService.StopOrigin.CALLBACK
        drive(MaaExecutionState.STOPPING, MaaExecutionState.ERROR)
        assertEquals(listOf(TaskEndRegistry.Reason.ABORTED), emitted)
    }

    @Test
    fun durationLimitStop_isDurationLimit() = runTest(dispatcher) {
        drive(MaaExecutionState.RUNNING)
        registry.armOnce { pendingSeen.add(it) }
        stopOrigin = MaaCompositionService.StopOrigin.RUN_DURATION_LIMIT
        drive(MaaExecutionState.STOPPING, MaaExecutionState.IDLE)
        assertEquals(listOf(TaskEndRegistry.Reason.DURATION_LIMIT), emitted)
        assertEquals(listOf(TaskEndRegistry.Reason.DURATION_LIMIT), pendingSeen)
    }

    /** 登记前就已手动停止：补跑须按手动停止，不能当自然结束 */
    @Test
    fun armAfterManualStop_backfillsManual() = runTest(dispatcher) {
        drive(MaaExecutionState.RUNNING)
        stopOrigin = MaaCompositionService.StopOrigin.USER
        drive(MaaExecutionState.STOPPING, MaaExecutionState.IDLE)
        registry.armOnce { pendingSeen.add(it) }
        delay(300)
        assertEquals(listOf(TaskEndRegistry.Reason.MANUAL), pendingSeen)
    }

    @Test
    fun armAfterNaturalEnd_backfillsNatural() = runTest(dispatcher) {
        drive(MaaExecutionState.RUNNING, MaaExecutionState.IDLE)
        registry.armOnce { pendingSeen.add(it) }
        delay(300)
        assertEquals(listOf(TaskEndRegistry.Reason.NATURAL), pendingSeen)
    }

    /** 启动失败没有结束边沿，补跑照旧按自然结束 */
    @Test
    fun armAfterStartFailure_backfillsNatural() = runTest(dispatcher) {
        drive(MaaExecutionState.RUNNING)
        stopOrigin = MaaCompositionService.StopOrigin.USER
        drive(MaaExecutionState.STOPPING, MaaExecutionState.IDLE)
        drive(MaaExecutionState.STARTING, MaaExecutionState.ERROR)
        registry.armOnce { pendingSeen.add(it) }
        delay(300)
        assertEquals(listOf(TaskEndRegistry.Reason.NATURAL), pendingSeen)
    }

    @Test
    fun startingToIdle_emitsNothing() = runTest(dispatcher) {
        drive(MaaExecutionState.STARTING, MaaExecutionState.IDLE)
        assertEquals(emptyList<TaskEndRegistry.Reason>(), emitted)
    }

    @Test
    fun closeGameOn_naturalEnd_stopsVirtualDisplay() = runTest(dispatcher) {
        TaskEndRegistry(composition, scope, closeGameOnEnd = { true }).start()
        drive(MaaExecutionState.RUNNING, MaaExecutionState.IDLE)
        coVerify(exactly = 1) { composition.stopVirtualDisplay() }
    }

    @Test
    fun closeGameOn_manualStop_keepsGame() = runTest(dispatcher) {
        TaskEndRegistry(composition, scope, closeGameOnEnd = { true }).start()
        stopOrigin = MaaCompositionService.StopOrigin.USER
        drive(MaaExecutionState.RUNNING, MaaExecutionState.STOPPING, MaaExecutionState.IDLE)
        coVerify(exactly = 0) { composition.stopVirtualDisplay() }
    }

    @Test
    fun closeGameOff_naturalEnd_keepsGame() = runTest(dispatcher) {
        drive(MaaExecutionState.RUNNING, MaaExecutionState.IDLE)
        coVerify(exactly = 0) { composition.stopVirtualDisplay() }
    }

    @Test
    fun orchestrationHold_defersTaskEndUntilReleasedOnce() = runTest(dispatcher) {
        registry.beginOrchestrationHold()
        registry.armOnce { pendingSeen.add(it) }
        drive(MaaExecutionState.RUNNING, MaaExecutionState.IDLE)
        assertEquals(emptyList<TaskEndRegistry.Reason>(), emitted)
        assertEquals(emptyList<TaskEndRegistry.Reason>(), pendingSeen)

        registry.endOrchestrationHold()
        delay(400)
        assertEquals(listOf(TaskEndRegistry.Reason.NATURAL), emitted)
        assertEquals(listOf(TaskEndRegistry.Reason.NATURAL), pendingSeen)
    }

    @Test
    fun nestedOrchestrationHolds_emitOnlyAfterOuterReleases() = runTest(dispatcher) {
        registry.beginOrchestrationHold()
        registry.beginOrchestrationHold()
        drive(MaaExecutionState.RUNNING, MaaExecutionState.IDLE)
        registry.endOrchestrationHold()
        delay(400)
        assertEquals(emptyList<TaskEndRegistry.Reason>(), emitted)

        registry.endOrchestrationHold()
        delay(400)
        assertEquals(listOf(TaskEndRegistry.Reason.NATURAL), emitted)
    }

    @Test
    fun armDuringHoldWithoutStateEdge_runsAfterRelease() = runTest(dispatcher) {
        registry.beginOrchestrationHold()
        registry.armOnce { pendingSeen.add(it) }
        delay(200)
        assertEquals(emptyList<TaskEndRegistry.Reason>(), pendingSeen)

        registry.endOrchestrationHold()
        delay(400)
        assertEquals(listOf(TaskEndRegistry.Reason.NATURAL), pendingSeen)
        assertEquals(listOf(TaskEndRegistry.Reason.NATURAL), emitted)
    }

    @Test
    fun closeGameOn_naturalEndDuringHold_closesOnlyOnRelease() = runTest(dispatcher) {
        val held = TaskEndRegistry(composition, scope, closeGameOnEnd = { true }).apply { start() }
        scope.launch { held.taskEnded.collect { emitted.add(it) } }
        held.beginOrchestrationHold()
        held.armOnce { pendingSeen.add(it) }
        drive(MaaExecutionState.RUNNING, MaaExecutionState.IDLE)
        coVerify(exactly = 0) { composition.stopVirtualDisplay() }

        held.endOrchestrationHold()
        delay(400)
        coVerify(exactly = 1) { composition.stopVirtualDisplay() }
        assertEquals(listOf(TaskEndRegistry.Reason.NATURAL), pendingSeen)
    }

    /** 编排内部失败（切号失败/超时）不得被当成手动停止吞掉整条编排结束后的清理动作 */
    @Test
    fun orchestrationAbortDuringHold_dispatchesAbortedOnlyAfterRelease() = runTest(dispatcher) {
        registry.beginOrchestrationHold()
        registry.armOnce { pendingSeen.add(it) }
        drive(MaaExecutionState.RUNNING)
        stopOrigin = MaaCompositionService.StopOrigin.ORCHESTRATION_ABORT
        drive(MaaExecutionState.STOPPING, MaaExecutionState.IDLE)
        assertEquals(emptyList<TaskEndRegistry.Reason>(), emitted)
        assertEquals(emptyList<TaskEndRegistry.Reason>(), pendingSeen)

        registry.endOrchestrationHold()
        delay(400)
        assertEquals(listOf(TaskEndRegistry.Reason.ABORTED), emitted)
        assertEquals(listOf(TaskEndRegistry.Reason.ABORTED), pendingSeen)
    }
}
