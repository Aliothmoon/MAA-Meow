package com.aliothmoon.maameow.schedule

import com.aliothmoon.maameow.data.preferences.AppSettingsManager
import com.aliothmoon.maameow.domain.launch.LaunchPipeline
import com.aliothmoon.maameow.domain.models.RunMode
import com.aliothmoon.maameow.schedule.data.ScheduleStrategyRepository
import com.aliothmoon.maameow.schedule.model.ExecutionResult
import com.aliothmoon.maameow.schedule.model.ScheduleStrategy
import com.aliothmoon.maameow.schedule.service.ScheduleAlarmManager
import com.aliothmoon.maameow.schedule.service.ScheduleTriggerHandler
import com.aliothmoon.maameow.schedule.service.ScheduleTriggerLogger
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import io.mockk.verifyOrder
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException

class ScheduleTriggerHandlerTest {
    private val repository = mockk<ScheduleStrategyRepository>()
    private val alarms = mockk<ScheduleAlarmManager>(relaxed = true)
    private val pipeline = mockk<LaunchPipeline>()
    private val logger = mockk<ScheduleTriggerLogger>(relaxed = true)
    private val settings = mockk<AppSettingsManager> {
        every { runMode } returns MutableStateFlow(RunMode.BACKGROUND)
    }
    private val handler = ScheduleTriggerHandler(
        repository, alarms, pipeline, logger, settings,
        readTimeoutMs = 200L,
    )
    private val strategy = ScheduleStrategy(id = "daily", name = "Daily", profileId = "profile-1")
    private val scheduledTime = 123_000L

    @Test
    fun nextAlarmExistsWhileStartupIsStillWaiting_andIsNotRearmedOnCompletion() = runBlocking {
        coEvery { repository.getById(strategy.id) } returns strategy
        val startup = Job()
        val entered = CompletableDeferred<Unit>()
        every { pipeline.execute(any()) } answers {
            verify(exactly = 1) { alarms.scheduleNext(strategy, scheduledTime) }
            entered.complete(Unit)
            startup
        }
        val trigger = launch { handler.handle(strategy.id, scheduledTime) }
        withTimeout(2_000L) { entered.await() }
        assertTrue(trigger.isActive)
        // 启动期间禁用，收尾不得用旧策略重新注册
        coEvery { repository.getById(strategy.id) } returns strategy.copy(enabled = false)
        startup.complete()
        trigger.join()
        verify(exactly = 1) { alarms.scheduleNext(strategy, scheduledTime) }
    }

    @Test
    fun readFailureRetriesOriginalTriggerWithoutLaunching() = runBlocking {
        coEvery { repository.getById(strategy.id) } throws IOException("disk unavailable")
        handler.handle(strategy.id, scheduledTime, retryCount = 2)
        verify(exactly = 1) { alarms.scheduleRetry(strategy.id, scheduledTime, 2) }
        verify(exactly = 0) { pipeline.execute(any()) }
        verify { logger.writeClosed(any(), any(), scheduledTime, ExecutionResult.FAILED_START, any(), any()) }
    }

    @Test
    fun slowReadRetriesInsteadOfReportingMissingStrategy() = runBlocking {
        coEvery { repository.getById(strategy.id) } coAnswers { awaitCancellation() }
        withTimeout(2_000L) { handler.handle(strategy.id, scheduledTime) }
        verify(exactly = 1) { alarms.scheduleRetry(strategy.id, scheduledTime, 0) }
        verify { logger.writeClosed(any(), any(), scheduledTime, ExecutionResult.FAILED_START, any(), any()) }
    }

    @Test
    fun deletedAndDisabledStrategiesDoNotLaunchOrRetry() = runBlocking {
        coEvery { repository.getById(strategy.id) } returns null
        handler.handle(strategy.id, scheduledTime)
        coEvery { repository.getById(strategy.id) } returns strategy.copy(enabled = false)
        handler.handle(strategy.id, scheduledTime)
        verify(exactly = 0) { alarms.scheduleNext(any(), any()) }
        verify(exactly = 0) { alarms.scheduleRetry(any(), any(), any()) }
        verify(exactly = 0) { pipeline.execute(any()) }
        // 残留的重试槽要一起撤
        verify(exactly = 2) { alarms.cancel(strategy.id) }
        verify(exactly = 0) { alarms.markFired(any(), any()) }
    }

    @Test
    fun firedSlotIsRecordedBeforeNextAlarm() = runBlocking {
        coEvery { repository.getById(strategy.id) } returns strategy
        every { pipeline.execute(any()) } returns Job().apply { complete() }
        handler.handle(strategy.id, scheduledTime)
        verifyOrder {
            alarms.markFired(strategy.id, scheduledTime)
            alarms.scheduleNext(strategy, scheduledTime)
        }
    }

    @Test
    fun cancellationDoesNotScheduleRetry() = runBlocking {
        val entered = CompletableDeferred<Unit>()
        coEvery { repository.getById(strategy.id) } coAnswers {
            entered.complete(Unit)
            awaitCancellation()
        }
        val trigger = launch { handler.handle(strategy.id, scheduledTime) }
        entered.await()
        trigger.cancelAndJoin()
        verify(exactly = 0) { alarms.scheduleRetry(any(), any(), any()) }
    }

    @Test
    fun peerStrategiesAreReconciledAfterSchedulingCurrent() = runBlocking {
        val peer = strategy.copy(id = "morning", name = "Morning")
        val all = listOf(strategy, peer)
        coEvery { repository.getById(strategy.id) } returns strategy
        coEvery { repository.getAll() } returns all
        every { pipeline.execute(any()) } returns Job().apply { complete() }

        handler.handle(strategy.id, scheduledTime)

        verifyOrder {
            alarms.markFired(strategy.id, scheduledTime)
            alarms.scheduleNext(strategy, scheduledTime)
            alarms.reconcile(all)
        }
    }

    @Test
    fun peerReconcileFailureDoesNotBlockCurrentLaunch() = runBlocking {
        coEvery { repository.getById(strategy.id) } returns strategy
        coEvery { repository.getAll() } throws IOException("transient read error")
        every { pipeline.execute(any()) } returns Job().apply { complete() }

        handler.handle(strategy.id, scheduledTime)

        verify(exactly = 1) { alarms.scheduleNext(strategy, scheduledTime) }
        verify(exactly = 1) { pipeline.execute(any()) }
    }
}
