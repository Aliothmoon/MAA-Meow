package com.aliothmoon.maameow.data.migration

import org.junit.Assert.assertEquals
import org.junit.Test

class LegacyResourcePathTest {

    @Test
    fun `old external resource paths become vfs paths`() {
        assertEquals(
            "/maa_vfs/base/resource/copilot/main/1-7.json",
            LegacyResourcePath.rewrite("/storage/emulated/0/Android/data/com.aliothmoon.maameow/files/Maa/resource/copilot/main/1-7.json"),
        )
        assertEquals(
            "/maa_vfs/base/resource/infrast/default.json",
            LegacyResourcePath.rewrite("/sdcard/Android/data/com.aliothmoon.maameow.dev/files/Maa/resource/infrast/default.json"),
        )
        assertEquals(
            "/maa_vfs/base/resource/custom_infrast/243.json",
            LegacyResourcePath.rewrite("\\storage\\emulated\\0\\Android\\data\\x\\files\\Maa\\resource\\custom_infrast\\243.json"),
        )
    }

    @Test
    fun `user files and vfs paths are left alone`() {
        listOf(
            "/maa_vfs/base/resource/copilot/main/1-7.json",
            "/storage/emulated/0/Android/data/com.aliothmoon.maameow/files/Maa/copilot/mine.json",
            "/storage/emulated/0/Download/resource/a.json",
            "",
        ).forEach { assertEquals(it, LegacyResourcePath.rewrite(it)) }
    }
}
