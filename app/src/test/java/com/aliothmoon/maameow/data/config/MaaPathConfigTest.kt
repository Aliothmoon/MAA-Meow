package com.aliothmoon.maameow.data.config

import android.content.Context
import io.mockk.every
import io.mockk.mockk
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test
import java.io.File

class MaaPathConfigTest {

    private lateinit var tempRoot: File

    @Before
    fun setUp() {
        tempRoot = File.createTempFile("maa_path_cfg", "").apply {
            delete()
            mkdirs()
        }
    }

    @After
    fun tearDown() {
        tempRoot.deleteRecursively()
    }

    @Test
    fun `rootDir resolves once to external dir or expected external path when null`() {
        val internalFiles = File(tempRoot, "internal_files").apply { mkdirs() }
        val internalCache = File(tempRoot, "internal_cache").apply { mkdirs() }
        val externalFiles = File(tempRoot, "external_files").apply { mkdirs() }

        var externalLookups = 0
        val mountedCtx = mockk<Context>(relaxed = true) {
            every { filesDir } returns internalFiles
            every { cacheDir } returns internalCache
            every { packageName } returns "com.aliothmoon.maameow.dev"
            every { getExternalFilesDir(null) } answers {
                externalLookups++
                externalFiles
            }
        }
        val mountedCfg = MaaPathConfig(mountedCtx)
        val expectedMounted = File(externalFiles, "Maa").absolutePath
        assertEquals(expectedMounted, mountedCfg.rootDir)
        assertEquals(expectedMounted, mountedCfg.rootDir)
        assertEquals(1, externalLookups)

        // 旧版磁盘 resource/ 路径统一归一化为 /maa_vfs/base/resource/（兼容 '/' 与 '\'）
        val legacyPath = File(mountedCfg.rootDir, "resource/copilot/main/1-7.json").absolutePath
        assertEquals("/maa_vfs/base/resource/copilot/main/1-7.json", mountedCfg.normalizeResourcePath(legacyPath))

        // getExternalFilesDir 返回 null 时回落到预期外置路径
        val nullExtCtx = mockk<Context>(relaxed = true) {
            every { filesDir } returns internalFiles
            every { cacheDir } returns internalCache
            every { packageName } returns "com.aliothmoon.maameow.dev"
            every { getExternalFilesDir(null) } returns null
        }
        val fallbackCfg = MaaPathConfig(nullExtCtx)
        assertEquals(
            File("/storage/emulated/0/Android/data/com.aliothmoon.maameow.dev/files/Maa").absolutePath,
            fallbackCfg.rootDir,
        )
        val expectedFallbackLegacy = File("/storage/emulated/0/Android/data/com.aliothmoon.maameow.dev/files/Maa/resource/infrast/default.json").absolutePath
        assertEquals("/maa_vfs/base/resource/infrast/default.json", fallbackCfg.normalizeResourcePath(expectedFallbackLegacy))
    }
}
