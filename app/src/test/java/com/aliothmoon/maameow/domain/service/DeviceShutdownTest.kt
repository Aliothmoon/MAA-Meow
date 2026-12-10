package com.aliothmoon.maameow.domain.service

import android.content.Context
import android.os.PowerManager
import com.aliothmoon.maameow.RemoteService
import com.aliothmoon.maameow.domain.launch.LaunchMutex
import com.aliothmoon.maameow.domain.models.ShutdownOnTaskEnd
import com.aliothmoon.maameow.domain.state.MaaExecutionState
import com.aliothmoon.maameow.manager.RemoteServiceManager
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.unmockkObject
import io.mockk.verify
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.AfterClass
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.BeforeClass
import org.junit.Test

class DeviceShutdownTest {

    private val dispatcher = StandardTestDispatcher()
    private lateinit var scope: CoroutineScope
    private lateinit var notice: ShutdownNotice
    private lateinit var remote: RemoteService

    private val ended = MutableSharedFlow<TaskEndRegistry.Reason>(extraBufferCapacity = 4)
    private val state = MutableStateFlow(MaaExecutionState.IDLE)
    private val mutex = LaunchMutex()

    @Volatile
    private var mode = ShutdownOnTaskEnd.ALWAYS

    @Volatile
    private var accepted = true

    @Volatile
    private var onCancel: (() -> Unit)? = null

    @Before
    fun setUp() {
        scope = CoroutineScope(SupervisorJob() + dispatcher)
        notice = mockk(relaxed = true) {
            every { showCountdown(any(), any()) } answers { onCancel = secondArg() }
        }
        remote = mockk { every { shutdown() } answers { accepted } }
        coEvery { RemoteServiceManager.useRemoteService<Boolean>(any(), any(), any()) } coAnswers {
            thirdArg<suspend (RemoteService) -> Boolean>().invoke(remote)
        }
        DeviceShutdown(
            context = mockk {
                every { getSystemService(Context.POWER_SERVICE) } returns mockk<PowerManager>(relaxed = true)
            },
            taskEndRegistry = mockk { every { taskEnded } returns ended },
            compositionService = mockk { every { state } returns this@DeviceShutdownTest.state },
            mutex = mutex,
            externalNotification = mockk(relaxed = true),
            telemetry = mockk(relaxed = true),
            notice = notice,
            mode = { mode },
            setMode = { mode = it },
            scope = scope,
        ).start()
    }

    @After
    fun tearDown() {
        scope.cancel()
    }

    private suspend fun end(reason: TaskEndRegistry.Reason = TaskEndRegistry.Reason.NATURAL) {
        delay(100)
        ended.emit(reason)
        delay(100)
    }

    @Test
    fun naturalEnd_shutsDownAfterCountdown() = runTest(dispatcher) {
        end()
        verify { notice.showCountdown(60_000L, any()) }
        delay(55_000)
        verify(exactly = 0) { remote.shutdown() }
        delay(10_000)
        verify(exactly = 1) { remote.shutdown() }
        assertFalse(mutex.tryAcquire("later"))
        assertEquals(ShutdownOnTaskEnd.ALWAYS, mode)
    }

    @Test
    fun once_isConsumedWhenCountdownStarts() = runTest(dispatcher) {
        mode = ShutdownOnTaskEnd.ONCE
        end()
        assertEquals(ShutdownOnTaskEnd.OFF, mode)
        delay(65_000)
        verify(exactly = 1) { remote.shutdown() }
    }

    /** 本轮已结束，仅本次作废，免得留到之后的定时轮次 */
    @Test
    fun manualStop_consumesOnceWithoutShutdown() = runTest(dispatcher) {
        mode = ShutdownOnTaskEnd.ONCE
        end(TaskEndRegistry.Reason.MANUAL)
        delay(65_000)
        verify(exactly = 0) { notice.showCountdown(any(), any()) }
        verify(exactly = 0) { remote.shutdown() }
        assertEquals(ShutdownOnTaskEnd.OFF, mode)
    }

    @Test
    fun manualStop_keepsAlways() = runTest(dispatcher) {
        end(TaskEndRegistry.Reason.MANUAL)
        delay(65_000)
        verify(exactly = 0) { remote.shutdown() }
        assertEquals(ShutdownOnTaskEnd.ALWAYS, mode)
    }

    @Test
    fun off_doesNothing() = runTest(dispatcher) {
        mode = ShutdownOnTaskEnd.OFF
        end(TaskEndRegistry.Reason.DURATION_LIMIT)
        delay(65_000)
        verify(exactly = 0) { notice.showCountdown(any(), any()) }
        verify(exactly = 0) { remote.shutdown() }
    }

    @Test
    fun cancelFromNotification_aborts() = runTest(dispatcher) {
        end()
        delay(10_000)
        onCancel!!.invoke()
        delay(60_000)
        verify(exactly = 0) { remote.shutdown() }
        verify { notice.dismiss() }
        assertTrue(mutex.tryAcquire("later"))
    }

    @Test
    fun newRunDuringCountdown_aborts() = runTest(dispatcher) {
        end(TaskEndRegistry.Reason.ABORTED)
        delay(10_000)
        state.value = MaaExecutionState.STARTING
        delay(60_000)
        verify(exactly = 0) { remote.shutdown() }
        verify { notice.dismiss() }
    }

    @Test
    fun rejected_releasesMutexAndNotifies() = runTest(dispatcher) {
        accepted = false
        end()
        delay(65_000)
        verify(exactly = 1) { remote.shutdown() }
        verify { notice.showFailed() }
        assertTrue(mutex.tryAcquire("later"))
    }

    /** 系统收下了却没关：等满宽限后放锁报失败 */
    @Test
    fun acceptedButStillRunning_releasesAfterGrace() = runTest(dispatcher) {
        end()
        delay(65_000)
        verify(exactly = 0) { notice.showFailed() }
        delay(60_000)
        verify { notice.showFailed() }
        assertTrue(mutex.tryAcquire("later"))
    }

    companion object {
        @JvmStatic
        @BeforeClass
        fun mockObjects() = mockkObject(RemoteServiceManager)

        @JvmStatic
        @AfterClass
        fun unmockObjects() = unmockkObject(RemoteServiceManager)
    }
}
