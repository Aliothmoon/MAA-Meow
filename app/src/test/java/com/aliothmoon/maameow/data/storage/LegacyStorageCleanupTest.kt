package com.aliothmoon.maameow.data.storage

import android.content.Context
import com.aliothmoon.maameow.constant.MaaFiles
import com.aliothmoon.maameow.data.config.MaaPathConfig
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class LegacyStorageCleanupTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun cleanupExternal_deletesOnlyLegacyResourceArtifacts_andPreservesUserData() = runBlocking {
        val internalFiles = tempFolder.newFolder("internal_files")
        val extFiles = tempFolder.newFolder("external_files")
        val extMaa = File(extFiles, MaaFiles.MAA).apply { mkdirs() }

        val oldRes = File(extMaa, "resource/tasks.json").apply { parentFile!!.mkdirs(); writeText("{}") }
        val oldCache = File(extMaa, "cache/resource/a.json").apply { parentFile!!.mkdirs(); writeText("{}") }
        val oldZip = File(extMaa, MaaFiles.LAST_RESOURCE_UPDATE_ZIP).apply { writeText("zip") }
        val oldVer = File(extMaa, MaaFiles.APP_VERSION_FILE).apply { writeText("100") }
        val oldDiag = File(internalFiles, "resource_init_diag.txt").apply { writeText("diag") }

        val copilot = File(extMaa, "copilot/my_stage.json").apply { parentFile!!.mkdirs(); writeText("keep1") }
        val infrast = File(extMaa, "custom_infrast/plan.json").apply { parentFile!!.mkdirs(); writeText("keep2") }
        val overrides = File(extMaa, "overrides/resource/tasks/tasks.json").apply { parentFile!!.mkdirs(); writeText("keep3") }
        val operbox = File(extMaa, "operbox/OperBoxData.json").apply { parentFile!!.mkdirs(); writeText("keep4") }
        val debugLog = File(extMaa, "debug/gui/meow.log").apply { parentFile!!.mkdirs(); writeText("keep5") }
        val avatar = File(extMaa, "cache/avatars/char_002_amiya.png").apply { parentFile!!.mkdirs(); writeText("keep6") }

        val context = mockk<Context> {
            every { filesDir } returns internalFiles
            every { getExternalFilesDir(null) } returns extFiles
        }
        val pathConfig = mockk<MaaPathConfig> {
            every { internalMaaDir } returns File(internalFiles, "maa").apply { mkdirs() }
        }

        val cleanup = LegacyStorageCleanup(context, pathConfig)
        cleanup.cleanupExternalResourcesIfNeeded()

        assertFalse(oldRes.exists())
        assertFalse(File(extMaa, MaaFiles.RESOURCE).exists())
        assertFalse(oldCache.exists())
        assertFalse(oldZip.exists())
        assertFalse(oldVer.exists())
        assertFalse(oldDiag.exists())

        assertEquals("keep1", copilot.readText())
        assertEquals("keep2", infrast.readText())
        assertEquals("keep3", overrides.readText())
        assertEquals("keep4", operbox.readText())
        assertEquals("keep5", debugLog.readText())
        assertEquals("keep6", avatar.readText())

        val recreated = File(extMaa, MaaFiles.APP_VERSION_FILE).apply { writeText("new") }
        cleanup.cleanupExternalResourcesIfNeeded()
        assertTrue(recreated.exists())
    }

    @Test
    fun cleanupExternal_doesNotWriteMarker_whenExternalFilesDirUnavailable() = runBlocking {
        val internalFiles = tempFolder.newFolder("internal_files3")
        val internalMaa = File(internalFiles, "maa").apply { mkdirs() }
        val extFiles = tempFolder.newFolder("external_files3")
        val extMaa = File(extFiles, MaaFiles.MAA).apply { mkdirs() }
        val oldRes = File(extMaa, "resource/tasks.json").apply { parentFile!!.mkdirs(); writeText("{}") }

        var availableExt: File? = null
        val context = mockk<Context> {
            every { filesDir } returns internalFiles
            every { getExternalFilesDir(null) } answers { availableExt }
        }
        val pathConfig = mockk<MaaPathConfig> {
            every { internalMaaDir } returns internalMaa
        }

        val cleanup = LegacyStorageCleanup(context, pathConfig)
        cleanup.cleanupExternalResourcesIfNeeded()

        assertFalse(File(internalMaa, ".legacy_cleaned_v1").exists())
        assertTrue(oldRes.exists())

        // 外置存储恢复可用后应自动补做清理并落盘标记
        availableExt = extFiles
        cleanup.cleanupExternalResourcesIfNeeded()

        assertFalse(oldRes.exists())
        assertTrue(File(internalMaa, ".legacy_cleaned_v1").isFile)
    }
}
