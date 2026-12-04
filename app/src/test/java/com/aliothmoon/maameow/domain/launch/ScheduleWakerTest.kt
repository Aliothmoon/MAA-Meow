package com.aliothmoon.maameow.domain.launch

import android.content.Intent
import com.aliothmoon.maameow.R
import com.aliothmoon.maameow.data.preferences.AppSettingsManager
import com.aliothmoon.maameow.domain.service.ScreenSaverController
import com.aliothmoon.maameow.domain.service.UnlockGestureReader
import com.aliothmoon.maameow.domain.service.WakeCredentialSource
import com.aliothmoon.maameow.domain.service.WakeUnlockEngine
import com.aliothmoon.maameow.schedule.service.ScheduleTriggerLogger
import com.aliothmoon.maameow.utils.i18n.UiText
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.just
import io.mockk.mockk
import io.mockk.runs
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.util.concurrent.atomic.AtomicBoolean

class ScheduleWakerTest {

    private lateinit var engine: WakeUnlockEngine
    private lateinit var settings: AppSettingsManager
    private lateinit var gestures: UnlockGestureReader
    private lateinit var screenSaver: ScreenSaverController
    private lateinit var log: ScheduleTriggerLogger.Session

    private val unlockType = MutableStateFlow("pin")
    private val wakeCred = MutableStateFlow("1234")
    private val keyguardLocked = AtomicBoolean(true)
    private val deviceLocked = AtomicBoolean(true)

    @Before
    fun setUp() {
        engine = mockk(relaxed = true)
        coEvery { engine.lastTrace() } returns null
        settings = mockk(relaxed = true) {
            every { wakeUnlockType } returns unlockType
            every { wakeCredential } returns wakeCred
        }
        gestures = mockk(relaxed = true)
        coEvery { gestures.readJson() } returns ""
        screenSaver = mockk(relaxed = true) {
            every { isShowing() } returns false
        }
        log = mockk(relaxed = true) {
            every { append(any()) } just runs
        }
        unlockType.value = "pin"
        wakeCred.value = "1234"
        keyguardLocked.set(true)
        deviceLocked.set(true)
    }

    private fun waker() = ScheduleWaker(
        engine = engine,
        credentials = WakeCredentialSource(settings, gestures),
        screenSaver = screenSaver,
        keyguardLocked = { keyguardLocked.get() },
        deviceLocked = { deviceLocked.get() },
        showIntent = { mockk<Intent>(relaxed = true) },
    )

    private fun request() = LaunchRequest(
        requestId = "req-1",
        source = LaunchSource.Schedule,
        profileId = "profile-1",
        displayName = "日服",
        scheduledTimeMs = 1_000L,
    )

    @Test
    fun wakeIpcFailed_whenKeyguardLocked_returnsIpcFailedInsteadOfLocked() = runBlocking {
        coEvery { engine.wakeAndLaunch(any(), any()) } returns WakeUnlockEngine.WakeLaunch(
            result = WakeUnlockEngine.WakeResult.IPC_FAILED,
            uiLaunched = false,
        )

        val step = waker().wake(
            request = request(),
            launchUi = true,
            before = WakeSnapshot(screenOn = false, keyguardLocked = true),
            log = log,
        )

        assertTrue("expected WakeStep.IpcFailed, got $step", step is WakeStep.IpcFailed)
        assertEquals("ipc_failed", step.failed?.result)
        assertEquals("pin", step.failed?.type)
        assertEquals(true, step.failed?.ready)
        assertEquals(true, step.failed?.coldWake)
        coVerify(exactly = 1) { engine.wakeAndLaunch(any(), any()) }
    }

    @Test
    fun wakeIpcFailed_whenKeyguardUnlocked_retriesLaunchOnlyAndSucceeds() = runBlocking {
        keyguardLocked.set(false)
        deviceLocked.set(false)
        coEvery { engine.wakeAndLaunch(isNull(inverse = true), any()) } returns WakeUnlockEngine.WakeLaunch(
            result = WakeUnlockEngine.WakeResult.IPC_FAILED,
            uiLaunched = false,
        )
        coEvery { engine.wakeAndLaunch(isNull(), any()) } returns WakeUnlockEngine.WakeLaunch(
            result = WakeUnlockEngine.WakeResult.OK,
            uiLaunched = true,
        )

        val step = waker().wake(
            request = request(),
            launchUi = true,
            before = WakeSnapshot(screenOn = true, keyguardLocked = false),
            log = log,
        )

        assertTrue("expected WakeStep.Ready, got $step", step is WakeStep.Ready)
        assertEquals("ipc_failed", step.failed?.result)
    }

    @Test
    fun wakeCredentialRejected_whenKeyguardLocked_stillReturnsLocked() = runBlocking {
        coEvery { engine.wakeAndLaunch(any(), any()) } returns WakeUnlockEngine.WakeLaunch(
            result = WakeUnlockEngine.WakeResult.CREDENTIAL_REJECTED,
            uiLaunched = false,
        )

        val step = waker().wake(
            request = request(),
            launchUi = true,
            before = WakeSnapshot(screenOn = false, keyguardLocked = true),
            log = log,
        )

        assertTrue("expected WakeStep.Locked, got $step", step is WakeStep.Locked)
        val locked = step as WakeStep.Locked
        assertEquals(R.string.notification_schedule_device_locked, (locked.message as UiText.Resource).resId)
        assertEquals("credential_rejected", locked.failed.result)
    }

    @Test
    fun wakeCredentialRequired_withoutPin_returnsLockedWithPinRequiredMessage() = runBlocking {
        unlockType.value = "swipe"
        wakeCred.value = ""
        coEvery { engine.wakeAndLaunch(any(), any()) } returns WakeUnlockEngine.WakeLaunch(
            result = WakeUnlockEngine.WakeResult.CREDENTIAL_REQUIRED,
            uiLaunched = false,
        )

        val step = waker().wake(
            request = request(),
            launchUi = true,
            before = WakeSnapshot(screenOn = false, keyguardLocked = true),
            log = log,
        )

        assertTrue("expected WakeStep.Locked, got $step", step is WakeStep.Locked)
        val locked = step as WakeStep.Locked
        assertEquals(R.string.notification_schedule_pin_required, (locked.message as UiText.Resource).resId)
        assertEquals("credential_required", locked.failed.result)
    }
}
