package com.aliothmoon.maameow.data.datasource

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.io.FileOutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

@RunWith(AndroidJUnit4::class)
class ZipExtractorDeviceTest {

    private val extractor = ZipExtractor()

    @Test
    fun extractsAndOverwritesConcurrentlyOnExternalFuse() = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val base = File(context.getExternalFilesDir("Maa")!!, "_zip_extractor_device_test")
        base.deleteRecursively()
        val dest = File(base, "out")
        val zip = File(base, "bundle.zip")
        try {
            base.mkdirs()
            val expected = linkedMapOf(
                "global/YoStarKR/resource/version.json" to """{"last_updated":"2026-12-02"}""",
                "global/YoStarJP/resource/ocr_replace.json" to """{"ok":true}""",
                "template/items/2003.png" to "png-bytes-2003",
            )
            repeat(197) { idx ->
                expected["template/batch_${idx % 8}/item_$idx.json"] = """{"idx":$idx}"""
            }
            writeZip(zip, expected + ("../escape.txt" to "blocked"))

            repeat(2) {
                val res = extractor.extract(
                    zipFile = zip,
                    destDir = dest,
                    pathFilter = { it.removePrefix("resource/") },
                    onProgress = {},
                )
                assertTrue("extract failed: ${res.exceptionOrNull()}", res.isSuccess)
                assertEquals(expected.size, res.getOrThrow())
            }
            assertFalse(File(base, "escape.txt").exists())
            assertEquals(
                """{"last_updated":"2026-12-02"}""",
                File(dest, "global/YoStarKR/resource/version.json").readText(),
            )
        } finally {
            base.deleteRecursively()
        }
    }

    @Test
    fun retriesWithBackoffBeforeFailingOnDirectoryCollision() = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val base = File(context.getExternalFilesDir("Maa")!!, "_zip_extractor_retry_test")
        base.deleteRecursively()
        val dest = File(base, "out")
        val zip = File(base, "collision.zip")
        try {
            base.mkdirs()
            File(dest, "global/YoStarKR/resource/version.json/blocker.txt").apply {
                parentFile!!.mkdirs()
                writeText("block")
            }
            writeZip(zip, mapOf("global/YoStarKR/resource/version.json" to "{}"))

            val startMs = System.currentTimeMillis()
            val res = extractor.extract(
                zipFile = zip,
                destDir = dest,
                pathFilter = { it.removePrefix("resource/") },
                onProgress = {},
            )
            val elapsedMs = System.currentTimeMillis() - startMs

            assertTrue(res.isFailure)
            assertTrue("expected backoff >= 300ms, got ${elapsedMs}ms", elapsedMs >= 300L)
        } finally {
            base.deleteRecursively()
        }
    }

    private fun writeZip(zipFile: File, entries: Map<String, String>) {
        ZipOutputStream(FileOutputStream(zipFile)).use { zos ->
            for ((rel, content) in entries) {
                zos.putNextEntry(ZipEntry("resource/$rel"))
                zos.write(content.toByteArray())
                zos.closeEntry()
            }
        }
    }
}
