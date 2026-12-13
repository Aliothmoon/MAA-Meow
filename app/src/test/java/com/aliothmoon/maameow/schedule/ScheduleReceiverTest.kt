package com.aliothmoon.maameow.schedule

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.PowerManager
import androidx.core.content.ContextCompat
import com.aliothmoon.maameow.data.preferences.AppSettingsManager
import com.aliothmoon.maameow.domain.models.RunMode
import com.aliothmoon.maameow.domain.service.RunTriggerSource
import com.aliothmoon.maameow.schedule.data.ScheduleStrategyRepository
import com.aliothmoon.maameow.schedule.model.ExecutionResult
import com.aliothmoon.maameow.schedule.model.ScheduleStrategy
import com.aliothmoon.maameow.schedule.receiver.ScheduleReceiver
import com.aliothmoon.maameow.schedule.service.ScheduleAlarmManager
import com.aliothmoon.maameow.schedule.service.ScheduleFailureReporter
import com.aliothmoon.maameow.schedule.service.ScheduleTriggerClaim
import com.aliothmoon.maameow.schedule.service.ScheduleTriggerLogger
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.just
import io.mockk.mockk
import io.mockk.mockkConstructor
import io.mockk.mockkObject
import io.mockk.mockkStatic
import io.mockk.runs
import io.mockk.spyk
import io.mockk.unmockkAll
import io.mockk.verify
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.koin.core.context.startKoin
import org.koin.core.context.stopKoin
import org.koin.dsl.module
import java.io.IOException

class ScheduleReceiverTest {
    private val strategy = ScheduleStrategy(id = "daily", name = "Daily", profileId = "profile-1")
    private val lock = mockk<PowerManager.WakeLock>(relaxed = true) {
        every { isHeld } returns true
    }
    private val context = mockk<Context> {
        every { getSystemService(Context.POWER_SERVICE) } returns mockk<PowerManager> {
            every { newWakeLock(any(), any()) } returns lock
        }
    }

    @Before
    fun setUp() {
        mockkObject(ScheduleTriggerClaim)
        every { ScheduleTriggerClaim.claim(any(), any(), any()) } returns true
        every { ScheduleTriggerClaim.markStarted(any(), any(), any(), any()) } just runs
        mockkConstructor(Intent::class)
        every { anyConstructed<Intent>().setClassName(any<Context>(), any()) } answers { self as Intent }
        every { anyConstructed<Intent>().setAction(any()) } answers { self as Intent }
        every { anyConstructed<Intent>().putExtra(any<String>(), any<String>()) } answers { self as Intent }
        every { anyConstructed<Intent>().putExtra(any<String>(), any<Long>()) } answers { self as Intent }
        every { anyConstructed<Intent>().putExtra(any<String>(), any<Int>()) } answers { self as Intent }
        mockkStatic(ContextCompat::class)
    }

    @After
    fun tearDown() {
        unmockkAll()
    }

    private fun trigger(retryCount: Int = 0) = mockk<Intent> {
        every { action } returns ScheduleAlarmManager.ACTION_SCHEDULE_TRIGGER
        every { getStringExtra(ScheduleAlarmManager.EXTRA_STRATEGY_ID) } returns strategy.id
        every { getLongExtra(ScheduleAlarmManager.EXTRA_SCHEDULED_TIME, 0L) } returns 123L
        every { getIntExtra(ScheduleAlarmManager.EXTRA_RETRY_COUNT, 0) } returns retryCount
    }

    @Test
    fun rejectedServiceRearmsBeforeWritingResult_andReleasesHandoffLock() = runBlocking {
        val repository = mockk<ScheduleStrategyRepository>()
        coEvery { repository.getById(strategy.id) } returns strategy
        coEvery { repository.recordExecutionResult(any(), any(), any(), any()) } throws IOException("disk full")
        val alarms = mockk<ScheduleAlarmManager>(relaxed = true)
        val triggerLogger = mockk<ScheduleTriggerLogger>(relaxed = true) {
            every { resolveMessage(any()) } returns "service start failed"
        }
        val settings = mockk<AppSettingsManager> {
            every { runMode } returns MutableStateFlow(RunMode.BACKGROUND)
        }
        startKoin {
            modules(module {
                single { repository }
                single { alarms }
                single { ScheduleFailureReporter(triggerLogger, repository, settings, mockk(relaxed = true), get()) }
            })
        }
        try {
            every { ContextCompat.startForegroundService(context, any()) } throws SecurityException("denied")
            val finished = CompletableDeferred<Unit>()
            val pending = mockk<BroadcastReceiver.PendingResult> {
                every { finish() } answers { finished.complete(Unit) }
            }
            val receiver = spyk(ScheduleReceiver())
            every { receiver.goAsync() } returns pending
            receiver.onReceive(context, trigger())
            withTimeout(2_000L) { finished.await() }
            verify(exactly = 1) { alarms.scheduleNext(strategy, 123L) }
            verify(exactly = 0) { alarms.scheduleRetry(any(), any(), any()) }
            verify(exactly = 1) {
                triggerLogger.writeClosed(
                    strategyId = strategy.id,
                    strategyName = strategy.name,
                    scheduledTimeMs = 123L,
                    result = ExecutionResult.FAILED_UI_LAUNCH,
                    message = any(),
                    runMode = RunMode.BACKGROUND.name,
                    triggerSource = RunTriggerSource.ALARM,
                )
            }
            coVerify(exactly = 1) { repository.recordExecutionResult(strategy.id, any(), "service start failed", any()) }
            verify(exactly = 1) { lock.release() }
            verify(exactly = 0) { ScheduleTriggerClaim.markStarted(any(), any(), any(), any()) }
        } finally {
            stopKoin()
        }
    }

    @Test
    fun startedAlarmIsMarkedForTheDaemon() {
        every { ContextCompat.startForegroundService(context, any()) } just runs

        ScheduleReceiver().onReceive(context, trigger())

        verify(exactly = 1) { ContextCompat.startForegroundService(context, any()) }
        verify(exactly = 1) { ScheduleTriggerClaim.markStarted(context, strategy.id, 123L, RunTriggerSource.ALARM) }
    }

    @Test
    fun alarmArrivingAfterDaemonStartedIsDropped_butOwnRetryStillRuns() {
        every { ScheduleTriggerClaim.claim(context, strategy.id, 123L) } returns false
        every { ScheduleTriggerClaim.startedBy(context, strategy.id, 123L) } returns RunTriggerSource.DAEMON
        every { ContextCompat.startForegroundService(context, any()) } just runs

        ScheduleReceiver().onReceive(context, trigger())
        verify(exactly = 0) { ContextCompat.startForegroundService(any(), any()) }

        ScheduleReceiver().onReceive(context, trigger(retryCount = 1))
        verify(exactly = 1) { ContextCompat.startForegroundService(context, any()) }
    }
}
