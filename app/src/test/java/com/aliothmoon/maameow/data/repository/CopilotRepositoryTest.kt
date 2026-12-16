package com.aliothmoon.maameow.data.repository

import com.aliothmoon.maameow.data.config.MaaPathConfig
import com.aliothmoon.maameow.data.model.CopilotConfig
import com.aliothmoon.maameow.data.model.copilot.CopilotListItem
import com.aliothmoon.maameow.data.resource.MaaFileSystem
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
import java.io.IOException

class CopilotRepositoryTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private fun repository(extRoot: File, internalMaa: File): CopilotRepository {
        val pathConfig = mockk<MaaPathConfig> {
            every { rootDir } returns extRoot.absolutePath
            every { internalMaaDir } returns internalMaa
        }
        val fileSystem = mockk<MaaFileSystem>(relaxed = true) {
            every { readUtf8(any()) } answers { File(firstArg<String>()).readText(Charsets.UTF_8) }
        }
        return CopilotRepository(pathConfig, fileSystem)
    }

    @Test
    fun saveCopilotJsonUsesExternalDirWhenWritable() = runBlocking {
        val extRoot = tempFolder.newFolder("ext_maa")
        val internalMaa = tempFolder.newFolder("internal_maa")
        val repo = repository(extRoot, internalMaa)

        val savedPath = repo.saveCopilotJson(112254, """{"stage_name":"1-7"}""")

        assertTrue(savedPath.startsWith(File(extRoot, "copilot").absolutePath))
        assertEquals("""{"stage_name":"1-7"}""", File(savedPath).readText(Charsets.UTF_8))
    }

    @Test
    fun saveCopilotJsonFallsBackToInternalDirWhenExternalUncreatable() = runBlocking {
        val blockedExtRoot = tempFolder.newFile("blocked_ext_maa")
        val internalMaa = tempFolder.newFolder("internal_maa")
        val repo = repository(blockedExtRoot, internalMaa)

        val byId = repo.saveCopilotJson(112254, """{"stage_name":"1-7"}""")
        val byName = repo.saveCopilotJsonByName("custom.json", """{"stage_name":"CE-6"}""")

        val expectedInternalDir = File(internalMaa, "copilot").absolutePath
        assertTrue(byId.startsWith(expectedInternalDir))
        assertTrue(byName.startsWith(expectedInternalDir))
        assertEquals("""{"stage_name":"1-7"}""", repo.readCopilotJson(byId))
        assertEquals("""{"stage_name":"CE-6"}""", repo.readCopilotJson(byName))
    }

    @Test
    fun failedExternalWriteKeepsExistingFileIntact() = runBlocking {
        val extRoot = tempFolder.newFolder("ext_maa")
        val internalMaa = tempFolder.newFolder("internal_maa")
        val repo = repository(extRoot, internalMaa)
        val first = repo.saveCopilotJson(112254, "old")
        // tmp 被占成目录，外置写在落 tmp 时失败
        assertTrue(File(extRoot, "copilot/112254.json.tmp").mkdirs())

        val second = repo.saveCopilotJson(112254, "new")

        assertEquals("old", File(first).readText(Charsets.UTF_8))
        assertTrue(second.startsWith(File(internalMaa, "copilot").absolutePath))
        assertEquals("new", File(second).readText(Charsets.UTF_8))
    }

    @Test
    fun stateFilesFallBackToInternalAndReconcileWhenExternalRecovers() = runBlocking {
        val extRoot = File(tempFolder.root, "switchable_ext_maa")
        assertTrue(extRoot.createNewFile())
        val internalMaa = tempFolder.newFolder("internal_maa")
        val repo = repository(extRoot, internalMaa)

        val fallbackItem = CopilotListItem(name = "1-7", filePath = "/internal/112254.json", copilotId = 112254)
        repo.saveTaskList(listOf(fallbackItem))
        repo.saveConfig(CopilotConfig(loopTimes = 5))

        assertEquals(listOf(fallbackItem), repo.loadTaskList())
        assertEquals(5, repo.loadConfig()?.loopTimes)
        assertTrue(File(internalMaa, "copilot/task_list.json").isFile)
        assertTrue(File(internalMaa, "copilot/config.json").isFile)

        assertTrue(extRoot.delete())
        assertTrue(extRoot.mkdirs())

        val recoveredItem = CopilotListItem(name = "CE-6", filePath = "/ext/112255.json", copilotId = 112255)
        repo.saveTaskList(listOf(recoveredItem))
        repo.saveConfig(CopilotConfig(loopTimes = 9))

        assertTrue(File(extRoot, "copilot/task_list.json").isFile)
        assertTrue(File(extRoot, "copilot/config.json").isFile)
        assertFalse(File(internalMaa, "copilot/task_list.json").exists())
        assertFalse(File(internalMaa, "copilot/config.json").exists())
        assertEquals(listOf(recoveredItem), repo.loadTaskList())
        assertEquals(9, repo.loadConfig()?.loopTimes)
    }

    @Test
    fun saveCopilotJsonThrowsIoExceptionWhenBothPrimaryAndFallbackFail() = runBlocking {
        val blockedExtRoot = tempFolder.newFile("blocked_ext_maa")
        val blockedInternalMaa = tempFolder.newFile("blocked_internal_maa")
        val repo = repository(blockedExtRoot, blockedInternalMaa)

        val thrown = runCatching { repo.saveCopilotJson(112254, """{"stage_name":"1-7"}""") }.exceptionOrNull()

        assertTrue(thrown is IOException)
        // 协程堆栈恢复会包裹一层 IOException，沿 cause 链取 suppressed
        val suppressed = generateSequence(thrown) { it.cause }
            .flatMap { it.suppressed.asSequence() }
            .toList()
        assertEquals(1, suppressed.size)
        assertTrue(suppressed[0] is IOException)
    }
}
