package com.aliothmoon.maameow.domain.service

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class MaaVfsPathsTest {

    @Test
    fun `packRelPath maps base and global resource paths like vfs_mount`() {
        assertEquals("tasks/tasks.json", MaaVfsPaths.packRelPath("/maa_vfs/base/resource/tasks/tasks.json"))
        assertEquals(
            "global/YoStarEN/resource/recruitment.json",
            MaaVfsPaths.packRelPath("/maa_vfs/global/YoStarEN/resource/recruitment.json"),
        )
        assertEquals("global/YoStarEN", MaaVfsPaths.packRelPath(MaaVfsPaths.globalRoot("YoStarEN")))
    }

    @Test
    fun `packRelPath leaves non resource paths alone`() {
        assertNull(MaaVfsPaths.packRelPath("/maa_vfs/base"))
        assertNull(MaaVfsPaths.packRelPath("/storage/emulated/0/Android/data/x/files/Maa/copilot/a.json"))
        assertNull(MaaVfsPaths.packRelPath("tasks/tasks.json"))
    }
}
