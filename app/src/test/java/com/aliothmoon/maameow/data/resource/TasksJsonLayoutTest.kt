package com.aliothmoon.maameow.data.resource

import com.aliothmoon.maameow.constant.MaaApi
import com.aliothmoon.maameow.data.api.MaaApiService
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class TasksJsonLayoutTest {

    @Test
    fun `root tasks json moves into tasks dir for main and global resources`() {
        assertEquals("tasks/tasks.json", TasksJsonLayout.nestedPath("tasks.json"))
        assertEquals(
            "global/YoStarEN/resource/tasks/tasks.json",
            TasksJsonLayout.nestedPath("global/YoStarEN/resource/tasks.json"),
        )
        assertNull(TasksJsonLayout.nestedPath("tasks/tasks.json"))
        assertNull(TasksJsonLayout.nestedPath("config.json"))
    }

    @Test
    fun `maa plus cache keys share the same layout`() {
        assertEquals("resource/tasks/tasks.json", MaaApiService.DiskCache.storageRelPath(MaaApi.TASKS_API))
        assertEquals(
            "resource/global/YoStarEN/resource/tasks/tasks.json",
            MaaApiService.DiskCache.storageRelPath(MaaApi.getGlobalTasksApi("YoStarEN")),
        )
        assertEquals(MaaApi.STAGE_ACTIVITY_API, MaaApiService.DiskCache.storageRelPath(MaaApi.STAGE_ACTIVITY_API))
    }
}
