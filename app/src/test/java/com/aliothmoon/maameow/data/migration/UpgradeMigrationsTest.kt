package com.aliothmoon.maameow.data.migration

import android.content.Context
import com.aliothmoon.maameow.BuildConfig
import com.aliothmoon.maameow.RemoteService
import com.aliothmoon.maameow.constant.MaaFiles
import com.aliothmoon.maameow.data.config.MaaPathConfig
import com.aliothmoon.maameow.data.migration.steps.ExtExtractedResources
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class UpgradeMigrationsTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private fun version(v: String): List<Int> =
        Regex("""^(\d+)\.(\d+)\.(\d+)""").find(v)!!.groupValues.drop(1).map(String::toInt)

    private fun compare(a: List<Int>, b: List<Int>) = a.zip(b).map { (x, y) -> x.compareTo(y) }.firstOrNull { it != 0 } ?: 0

    /** 到期提醒：发版后 2 个小版本整块删掉迁移代码与这条测试 */
    @Test
    fun `migrations are removed once they reach removableSince`() {
        val current = version(BuildConfig.VERSION_NAME)
        val migrations = UpgradeMigrations(mockk(relaxed = true), mockk(relaxed = true)).all
        migrations.forEach {
            assertTrue(
                "${it.id} 已到可删除版本 ${it.removableSince}（当前 ${BuildConfig.VERSION_NAME}），删掉这项迁移",
                compare(current, version(it.removableSince)) < 0,
            )
        }
        assertEquals(migrations.size, migrations.map { it.id }.toSet().size)
    }

    @Test
    fun `ext-extracted-resources deletes only legacy artifacts and repeats when they come back`() = runBlocking {
        val internal = tmp.newFolder("internal")
        val ext = tmp.newFolder("ext")
        val maa = File(ext, MaaFiles.MAA).apply { mkdirs() }
        val oldRes = File(maa, "resource/tasks.json").apply { parentFile!!.mkdirs(); writeText("{}") }
        val oldCache = File(maa, "cache/resource/a.json").apply { parentFile!!.mkdirs(); writeText("{}") }
        val oldZip = File(maa, MaaFiles.LAST_RESOURCE_UPDATE_ZIP).apply { writeText("zip") }
        val oldVer = File(maa, MaaFiles.APP_VERSION_FILE).apply { writeText("100") }
        val oldDiag = File(internal, "resource_init_diag.txt").apply { writeText("diag") }
        val keep = listOf(
            File(maa, "copilot/my_stage.json"),
            File(maa, "custom_infrast/plan.json"),
            File(maa, "overrides/resource/tasks/tasks.json"),
            File(maa, "operbox/OperBoxData.json"),
            File(maa, "debug/gui/meow.log"),
            File(maa, "cache/avatars/char_002_amiya.png"),
        ).onEach { it.parentFile!!.mkdirs(); it.writeText("keep") }

        val context = mockk<Context> {
            every { filesDir } returns internal
            every { getExternalFilesDir(null) } returns ext
        }
        val step = ExtExtractedResources(context)
        assertTrue(step.isNeeded())
        step.run()
        listOf(oldRes, oldCache, oldZip, oldVer, oldDiag).forEach { assertFalse(it.path, it.exists()) }
        keep.forEach { assertEquals("keep", it.readText()) }
        assertFalse(step.isNeeded())

        // 降级回旧版再升上来又解压出来时，条件判断会再清一次
        File(maa, "resource/tasks.json").apply { parentFile!!.mkdirs(); writeText("{}") }
        assertTrue(step.isNeeded())
    }

    @Test
    fun `remote migrations run once per process and retry after failure`() = runBlocking {
        val pathConfig = mockk<MaaPathConfig> { every { rootDir } returns "/sdcard/Android/data/x/files/Maa" }
        val migrations = UpgradeMigrations(mockk(relaxed = true), pathConfig)
        var purgeCalls = 0
        val remote = mockk<RemoteService> {
            every { runCleanup(any()) } returns 1
            every { purgeLegacyElevatedFiles(any()) } answers {
                if (++purgeCalls == 1) throw IllegalStateException("binder died") else 3
            }
        }
        migrations.onRemoteConnected(remote)
        migrations.onRemoteConnected(remote)
        migrations.onRemoteConnected(remote)
        verify(exactly = 1) { remote.runCleanup(any()) }
        verify(exactly = 2) { remote.purgeLegacyElevatedFiles(any()) }
    }
}
