package com.aliothmoon.maameow.data.core

import com.aliothmoon.maameow.domain.service.MaaVfsPaths
import com.aliothmoon.maameow.utils.JsonUtils
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class CoreLayoutTest {

    @get:Rule
    val tmp = TemporaryFolder()

    @Test
    fun `layers keep the override order for a customized global client`() {
        val layers = CoreLayout.layers(
            globalClient = "YoStarEN",
            hasGamePackage = true,
            hotUpdateFiles = listOf("tasks/tasks.json", "global/YoStarEN/resource/tasks/tasks.json"),
            hasGlobalBase = true,
            hasOverrides = true,
        )
        assertEquals(
            listOf(
                MaaVfsPaths.BASE_ROOT,
                MaaVfsPaths.GAME_PACKAGE_ROOT,
                MaaVfsPaths.HOT_UPDATE_ROOT,
                "/maa_vfs/base/resource/global/YoStarEN",
                "/maa_vfs/hot_update/resource/global/YoStarEN",
                MaaVfsPaths.OVERRIDES_ROOT,
            ),
            layers,
        )
    }

    @Test
    fun `layers skip what was not handed over`() {
        assertEquals(
            listOf(MaaVfsPaths.BASE_ROOT),
            CoreLayout.layers(null, hasGamePackage = false, hotUpdateFiles = emptyList(), hasGlobalBase = true, hasOverrides = false),
        )
        // 另一个全球服的热更不算本服的热更层
        assertEquals(
            listOf(MaaVfsPaths.BASE_ROOT, MaaVfsPaths.HOT_UPDATE_ROOT, "/maa_vfs/base/resource/global/YoStarJP"),
            CoreLayout.layers(
                "YoStarJP",
                hasGamePackage = false,
                hotUpdateFiles = listOf("global/YoStarEN/resource/tasks/tasks.json"),
                hasGlobalBase = true,
                hasOverrides = false,
            ),
        )
    }

    @Test
    fun `mirror copies changes and drops files removed from the source`() {
        val src = tmp.newFolder("src")
        val dst = tmp.newFolder("dst")
        File(src, "tasks/tasks.json").apply { parentFile!!.mkdirs() }.writeText("v1")
        File(src, "a.json").writeText("a")
        File(dst, "stale/old.json").apply { parentFile!!.mkdirs() }.writeText("old")

        assertEquals(listOf("a.json", "tasks/tasks.json"), CoreLayout.mirror(src, dst))
        assertEquals("v1", File(dst, "tasks/tasks.json").readText())
        assertFalse(File(dst, "stale").exists())

        File(src, "tasks/tasks.json").apply {
            writeText("v2-longer")
            setLastModified(lastModified() + 5_000)
        }
        File(src, "a.json").delete()
        assertEquals(listOf("tasks/tasks.json"), CoreLayout.mirror(src, dst))
        assertEquals("v2-longer", File(dst, "tasks/tasks.json").readText())
        assertFalse(File(dst, "a.json").exists())
    }

    @Test
    fun `task files are staged by content and paths rewritten`() {
        val stage = tmp.newFolder("stage")
        val ext = tmp.newFolder("ext")
        val a = File(ext, "1-7.json").apply { writeText("""{"stage":"1-7"}""") }
        val b = File(ext, "1-8.json").apply { writeText("""{"stage":"1-8"}""") }
        val pa = a.invariantSeparatorsPath
        val pb = b.invariantSeparatorsPath
        val params = """{"filename":"$pa","copilot_list":[{"filename":"$pb"}],"formation":true,""" +
            """"builtin":"/maa_vfs/base/resource/copilot/x.json"}"""

        val staged = CoreLayout.stageTaskFiles("Copilot", params, stage)
        val json = JsonUtils.common.parseToJsonElement(staged.params).jsonObject
        val first = json["filename"]!!.jsonPrimitive.content
        val second = json["copilot_list"]!!.jsonArray[0].jsonObject["filename"]!!.jsonPrimitive.content
        assertTrue(first, first.matches(Regex("/maa_vfs/copilot/[0-9a-f]{16}/1-7\\.json")))
        assertTrue(second.endsWith("/1-8.json") && second != first)
        assertEquals("/maa_vfs/base/resource/copilot/x.json", json["builtin"]!!.jsonPrimitive.content)
        assertEquals("true", json["formation"]!!.jsonPrimitive.content)
        assertEquals(setOf(first, second), staged.files.keys)
        assertEquals("""{"stage":"1-7"}""", staged.files.getValue(first).readText())

        // 同名文件改了内容：新内容落到新哈希目录，已入队任务引用的旧文件不动
        a.writeText("""{"stage":"1-7","v":2}""")
        val again = CoreLayout.stageTaskFiles("Copilot", params, stage)
        val newPath = JsonUtils.common.parseToJsonElement(again.params).jsonObject["filename"]!!.jsonPrimitive.content
        assertTrue(newPath != first)
        assertEquals("""{"stage":"1-7"}""", staged.files.getValue(first).readText())
    }

    @Test
    fun `params without real files are left untouched`() {
        val params = """{"stage":"1-7","path":"/no/such/file.json"}"""
        val staged = CoreLayout.stageTaskFiles("Fight", params, tmp.newFolder())
        assertEquals(params, staged.params)
        assertTrue(staged.files.isEmpty())
        assertEquals("not json", CoreLayout.stageTaskFiles("Fight", "not json", tmp.newFolder()).params)
    }

    @Test
    fun `game package config replaces package names and clears connections`() {
        val base = """{"version":"1.0","packageName":{"Official":"com.hypergryph.arknights"},"connection":[{"configName":"General"}]}"""
        val json = JsonUtils.common.parseToJsonElement(
            CoreLayout.gamePackageConfig(base, mapOf("YoStarKR" to "com.example.kr")),
        ).jsonObject
        assertEquals("com.example.kr", json["packageName"]!!.jsonObject["YoStarKR"]!!.jsonPrimitive.content)
        assertEquals(1, json["packageName"]!!.jsonObject.size)
        assertTrue(json["connection"]!!.jsonArray.isEmpty())
        assertEquals("1.0", json["version"]!!.jsonPrimitive.content)
    }
}
