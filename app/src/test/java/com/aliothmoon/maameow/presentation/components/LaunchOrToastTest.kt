package com.aliothmoon.maameow.presentation.components

import android.content.ActivityNotFoundException
import android.content.Context
import android.widget.Toast
import androidx.activity.result.ActivityResultLauncher
import com.aliothmoon.maameow.R
import io.mockk.every
import io.mockk.justRun
import io.mockk.mockk
import io.mockk.mockkStatic
import io.mockk.unmockkStatic
import io.mockk.verify
import org.junit.After
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class LaunchOrToastTest {
    private val context = mockk<Context>()
    private val launcher = mockk<ActivityResultLauncher<String>>()
    private val toast = mockk<Toast>()

    @Before
    fun setUp() {
        mockkStatic(Toast::class)
        every { Toast.makeText(context, any<Int>(), any()) } returns toast
        justRun { toast.show() }
    }

    @After
    fun tearDown() = unmockkStatic(Toast::class)

    @Test
    fun launchesPickerWithoutToast() {
        justRun { launcher.launch("a.json") }

        assertTrue(launcher.launchOrToast(context, "a.json"))

        verify(exactly = 1) { launcher.launch("a.json") }
        verify(exactly = 0) { toast.show() }
    }

    @Test
    fun missingPickerShowsToastInsteadOfCrashing() {
        every { launcher.launch(any()) } throws ActivityNotFoundException()

        assertFalse(launcher.launchOrToast(context, "a.json"))

        verify(exactly = 1) { Toast.makeText(context, R.string.file_picker_unavailable, Toast.LENGTH_SHORT) }
        verify(exactly = 1) { toast.show() }
    }
}
