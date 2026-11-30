package com.aliothmoon.maameow.utils.log

import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class RemoteLogRingSlotsTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun orderOldestToNewest_placesEmptyFirstAndNewestNonEmptyLast() {
        val dir = tempFolder.newFolder("remote")
        val slots = RemoteLogRingSlots.allSlotFiles(dir, slotCount = 4)
        slots[1].writeText("")
        slots[2].writeText("recent")
        slots[2].setLastModified(20_000L)
        slots[3].writeText("older")
        slots[3].setLastModified(10_000L)

        val ordered = RemoteLogRingSlots.orderOldestToNewest(slots)

        assertEquals(listOf("remote.0.log", "remote.1.log", "remote.3.log", "remote.2.log"), ordered.map { it.name })
        assertEquals("remote.2.log", RemoteLogRingSlots.newestSlotFile(dir, slotCount = 4).name)
    }

    @Test
    fun orderOldestToNewest_allMissing_preservesStableOrder() {
        val dir = tempFolder.newFolder("remote_fresh")
        val slots = RemoteLogRingSlots.allSlotFiles(dir, slotCount = 3)

        val ordered = RemoteLogRingSlots.orderOldestToNewest(slots)

        assertEquals(listOf("remote.0.log", "remote.1.log", "remote.2.log"), ordered.map { it.name })
    }
}
