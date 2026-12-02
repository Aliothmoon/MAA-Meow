package com.aliothmoon.maameow.data.datasource

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.withContext
import timber.log.Timber
import java.io.BufferedInputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.zip.ZipInputStream

class ZipExtractor {

    companion object {
        private const val MAX_CONCURRENCY = 4
        private const val MAX_WRITE_RETRIES = 3
        private const val RETRY_INITIAL_DELAY_MS = 120L
        private const val PROGRESS_INTERVAL_MS = 100L
    }

    data class ExtractProgress(
        val progress: Int,
        val current: Int,
        val total: Int,
    )

    suspend fun extract(
        zipFile: File,
        destDir: File,
        pathFilter: (String) -> String?,
        onProgress: (ExtractProgress) -> Unit,
    ): Result<Int> {
        return try {
            val startTime = System.currentTimeMillis()
            Timber.d("开始解压: ${zipFile.name}, 大小: ${zipFile.length() / 1024}KB")

            val destCanonical = destDir.canonicalFile
            val extractedCount = AtomicInteger(0)
            val totalBytes = AtomicLong(0)
            val lastUpdateTime = AtomicLong(System.currentTimeMillis())
            val permits = Runtime.getRuntime().availableProcessors().coerceIn(1, MAX_CONCURRENCY)
            val semaphore = Semaphore(permits)

            val totalFiles = countFiles(zipFile, destCanonical, pathFilter)
            Timber.d("文件总数: $totalFiles")
            onProgress(ExtractProgress(0, 0, totalFiles))

            withContext(Dispatchers.IO) {
                coroutineScope {
                    ZipInputStream(BufferedInputStream(FileInputStream(zipFile))).use { zis ->
                        var entry = zis.nextEntry
                        while (entry != null) {
                            if (!entry.isDirectory) {
                                val targetPath = pathFilter(entry.name)
                                val file = targetPath?.let { resolveSafeTarget(destCanonical, it) }
                                if (targetPath != null && file == null) {
                                    Timber.w("跳过越界压缩条目: %s", entry.name)
                                }
                                if (file != null) {
                                    // 读前取许可，控内存与 FUSE 写并发
                                    semaphore.acquire()
                                    val data = try {
                                        zis.readBytes()
                                    } catch (t: Throwable) {
                                        semaphore.release()
                                        throw t
                                    }
                                    val size = entry.size

                                    launch {
                                        try {
                                            writeEntryWithRetry(file, data)

                                            val count = extractedCount.incrementAndGet()
                                            totalBytes.addAndGet(size)

                                            val now = System.currentTimeMillis()
                                            val lastTime = lastUpdateTime.get()
                                            if ((now - lastTime >= PROGRESS_INTERVAL_MS || count == totalFiles) &&
                                                lastUpdateTime.compareAndSet(lastTime, now)
                                            ) {
                                                val progress =
                                                    if (totalFiles > 0) (count * 100 / totalFiles) else 0
                                                onProgress(ExtractProgress(progress, count, totalFiles))
                                            }
                                        } finally {
                                            semaphore.release()
                                        }
                                    }
                                }
                            }
                            zis.closeEntry()
                            entry = zis.nextEntry
                        }
                    }
                }
            }

            val totalTime = System.currentTimeMillis() - startTime
            Timber.i("解压完成: ${extractedCount.get()} 个文件, 耗时: ${totalTime}ms")

            Result.success(extractedCount.get())
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Timber.e(e, "解压失败")
            Result.failure(e)
        }
    }

    private suspend fun writeEntryWithRetry(file: File, data: ByteArray) {
        var lastError: IOException? = null
        repeat(MAX_WRITE_RETRIES) { attempt ->
            try {
                file.parentFile?.mkdirs()
                // 外部 FUSE 原地覆写偶发 EACCES，先删再建
                if (attempt > 0 && file.exists()) {
                    file.setWritable(true)
                    file.delete()
                }
                FileOutputStream(file).use { it.write(data) }
                return
            } catch (e: IOException) {
                lastError = e
                if (attempt < MAX_WRITE_RETRIES - 1) {
                    val delayMs = RETRY_INITIAL_DELAY_MS * (1L shl attempt)
                    Timber.w(
                        "解压写入重试 %d/%d (%dms): %s (%s)",
                        attempt + 1,
                        MAX_WRITE_RETRIES,
                        delayMs,
                        file.name,
                        e.message,
                    )
                    delay(delayMs)
                }
            }
        }
        throw lastError ?: IOException("Failed to write ${file.absolutePath}")
    }

    private fun countFiles(
        zipFile: File,
        destCanonical: File,
        pathFilter: (String) -> String?,
    ): Int {
        var count = 0
        ZipInputStream(BufferedInputStream(FileInputStream(zipFile))).use { zis ->
            var entry = zis.nextEntry
            while (entry != null) {
                if (!entry.isDirectory) {
                    val targetPath = pathFilter(entry.name)
                    if (targetPath != null && resolveSafeTarget(destCanonical, targetPath) != null) {
                        count++
                    }
                }
                zis.closeEntry()
                entry = zis.nextEntry
            }
        }
        return count
    }

    private fun resolveSafeTarget(destCanonical: File, relativePath: String): File? {
        if (relativePath.isBlank()) return null
        val target = File(destCanonical, relativePath).canonicalFile
        val prefix = destCanonical.path + File.separator
        return target.takeIf { it.path.startsWith(prefix) }
    }
}
