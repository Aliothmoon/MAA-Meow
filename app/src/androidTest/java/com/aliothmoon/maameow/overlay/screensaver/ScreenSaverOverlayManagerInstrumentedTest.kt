package com.aliothmoon.maameow.overlay.screensaver

import android.provider.Settings
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.junit.After
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.Timeout
import org.junit.runner.RunWith
import org.koin.core.context.GlobalContext

@RunWith(AndroidJUnit4::class)
class ScreenSaverOverlayManagerInstrumentedTest {

    @get:Rule
    val timeout: Timeout = Timeout.seconds(30)

    private val manager: ScreenSaverOverlayManager
        get() = GlobalContext.get().get()

    @After
    fun tearDown() = runBlocking {
        manager.hide()
    }

    @Test
    fun showThenHide_attachedOverlay_detachesCleanlyFromIoDispatcher() = runBlocking {
        val ctx = InstrumentationRegistry.getInstrumentation().targetContext
        assumeTrue("Requires SYSTEM_ALERT_WINDOW permission", Settings.canDrawOverlays(ctx))

        assertTrue(manager.show())
        assertTrue(manager.isShowing())
        delay(500)

        withContext(Dispatchers.IO) {
            manager.hide()
        }

        assertFalse(manager.isShowing())
    }

    @Test
    fun showThenImmediateHide_beforeFirstTraversal_detachesCleanly() = runBlocking {
        val ctx = InstrumentationRegistry.getInstrumentation().targetContext
        assumeTrue("Requires SYSTEM_ALERT_WINDOW permission", Settings.canDrawOverlays(ctx))

        withContext(Dispatchers.Main.immediate) {
            assertTrue(manager.show())
            manager.hide()
        }

        assertFalse(manager.isShowing())
    }
}
