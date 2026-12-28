package com.aliothmoon.maameow.presentation.view.panel.mall

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class MallPickerRowsTest {
    @Test
    fun smallWindowsFitWholeRowsAtTheMeasuredDensities() {
        // 1280×720 横屏、640×1136 竖屏，系统字号均为 130%。
        assertEquals(MallPickerRows(3, 112), mallPickerRows(337, 105))
        assertEquals(MallPickerRows(4, 109), mallPickerRows(436, 94))
        assertEquals(MallPickerRows(6, 130), mallPickerRows(811, 130))
    }

    @Test
    fun listIsBoundedBySixRowsAndKeepsTheMinimumTouchHeight() {
        for (minRow in listOf(52, 94, 105, 130)) {
            for (available in 0..minRow * 8) {
                val rows = mallPickerRows(available, minRow)
                assertTrue(rows.count in 1..6)
                assertTrue(rows.rowPx >= minRow)
                assertTrue(rows.listPx <= available.coerceIn(minRow, minRow * 6))
                if (available in minRow until minRow * 6) {
                    assertTrue(available - rows.listPx < rows.count)
                }
            }
        }
    }
}
