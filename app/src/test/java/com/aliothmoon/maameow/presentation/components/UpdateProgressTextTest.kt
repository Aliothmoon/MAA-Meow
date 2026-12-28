package com.aliothmoon.maameow.presentation.components

import com.aliothmoon.maameow.data.model.update.UpdateProcessState
import org.junit.Assert.assertEquals
import org.junit.Test

class UpdateProgressTextTest {

    @Test
    fun percentOnlyWhenTotalIsKnown() {
        val mb = 1024L * 1024
        assertEquals("45%", state(progress = 45, downloaded = 45 * mb, total = 100 * mb).progressText())
        assertEquals("12.5 MB", state(downloaded = 25 * mb / 2).progressText())
        assertEquals("", state().progressText())
    }

    private fun state(progress: Int = 0, downloaded: Long = 0, total: Long = 0) =
        UpdateProcessState.Downloading(progress, "", downloaded, total)
}
