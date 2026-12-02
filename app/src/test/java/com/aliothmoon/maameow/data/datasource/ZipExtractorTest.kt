package com.aliothmoon.maameow.data.datasource

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.FileOutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

class ZipExtractorTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private val extractor = ZipExtractor()

    @Test
    fun extractsFilteredFilesAndSkipsZipSlip() = runBlocking {
        val zip = createZip(
            "MaaResource-main/resource/version.json" to """{"last_updated":"2026-12-02"}""",
            "MaaResource-main/resource/global/YoStarKR/resource/recruitment.json" to "{}",
            "MaaResource-main/README.md" to "ignored",
            "MaaResource-main/resource/../escape.txt" to "bad",
        )
        val dest = tmp.newFolder("dest")

        val result = extractor.extract(
            zipFile = zip,
            destDir = dest,
            pathFilter = { name ->
                name.removePrefix("MaaResource-main/")
                    .takeIf { it.startsWith("resource/") }
                    ?.removePrefix("resource/")
            },
            onProgress = {},
        )

        assertTrue(result.isSuccess)
        assertEquals(2, result.getOrThrow())
        assertEquals("""{"last_updated":"2026-12-02"}""", File(dest, "version.json").readText())
        assertEquals("{}", File(dest, "global/YoStarKR/resource/recruitment.json").readText())
        assertFalse(File(dest.parentFile, "escape.txt").exists())
    }

    @Test
    fun retriesAndUnlinksReadOnlyTargetBeforeOverwrite() = runBlocking {
        val dest = tmp.newFolder("dest_ro")
        val existing = File(dest, "global/YoStarKR/resource/version.json").apply {
            parentFile!!.mkdirs()
            writeText("old")
            setWritable(false)
        }
        val zip = createZip("resource/global/YoStarKR/resource/version.json" to "new-content")

        val result = extractor.extract(
            zipFile = zip,
            destDir = dest,
            pathFilter = { it.removePrefix("resource/") },
            onProgress = {},
        )

        assertTrue("expected retry overwrite to succeed: ${result.exceptionOrNull()}", result.isSuccess)
        assertEquals("new-content", existing.readText())
    }

    @Test
    fun returnsFailureWhenTargetIsNonEmptyDirectory() = runBlocking {
        val dest = tmp.newFolder("dest_dir_collision")
        File(dest, "version.json/nested.txt").apply {
            parentFile!!.mkdirs()
            writeText("blocker")
        }
        val zip = createZip("resource/version.json" to "content")

        val result = extractor.extract(
            zipFile = zip,
            destDir = dest,
            pathFilter = { it.removePrefix("resource/") },
            onProgress = {},
        )

        assertTrue(result.isFailure)
    }

    private fun createZip(vararg entries: Pair<String, String>): File {
        val file = tmp.newFile("test_${System.nanoTime()}.zip")
        ZipOutputStream(FileOutputStream(file)).use { zos ->
            for ((name, content) in entries) {
                zos.putNextEntry(ZipEntry(name))
                zos.write(content.toByteArray())
                zos.closeEntry()
            }
        }
        return file
    }
}
