package com.aliothmoon.maameow.remote.worker

import com.aliothmoon.maameow.remote.CoreMount
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class CoreWireContractTest {

    private val header: String by lazy {
        val file = sequenceOf(
            File("src/main/native/worker/worker_proto.h"),
            File("app/src/main/native/worker/worker_proto.h"),
        ).firstOrNull { it.isFile }
        assertNotNull("worker_proto.h not found", file)
        file!!.readText()
    }

    /** 解析 `enum Name : type { kA = 1, kB, ... };`，返回 枚举项 → 值 */
    private fun enumValues(name: String): Map<String, Int> {
        val body = Regex("""enum $name\b[^{]*\{(.*?)\};""", RegexOption.DOT_MATCHES_ALL)
            .find(header)?.groupValues?.get(1)
        assertNotNull("enum $name not found", body)
        val out = LinkedHashMap<String, Int>()
        var next = 0
        body!!.lines().map { it.substringBefore("//").trim().trimEnd(',') }.filter { it.isNotEmpty() }.forEach {
            val parts = it.split("=").map(String::trim)
            val value = if (parts.size == 2) parts[1].toInt() else next
            out[parts[0]] = value
            next = value + 1
        }
        return out
    }

    private fun snake(cName: String) =
        cName.removePrefix("k").replace(Regex("([a-z0-9])([A-Z])"), "$1_$2").uppercase()

    private fun constants(prefix: String = ""): Map<String, Int> =
        CoreWire::class.java.declaredFields
            .filter { it.type == Int::class.javaPrimitiveType && java.lang.reflect.Modifier.isStatic(it.modifiers) }
            .filter { it.name.startsWith(prefix) }
            .associate { it.name to it.getInt(null) }

    @Test
    fun `ctrl types match worker_proto`() {
        val native = enumValues("CtrlType")
        val kotlin = constants()
        val mirrored = native.filterKeys { snake(it) in kotlin }
        assertTrue("too few ctrl types mirrored: $mirrored", mirrored.size >= 21)
        mirrored.forEach { (c, v) -> assertEquals(c, v, kotlin[snake(c)]) }
    }

    @Test
    fun `status codes match worker_proto`() {
        val kotlin = constants("STATUS_")
        val native = enumValues("Status")
        assertEquals(kotlin.size, native.size)
        native.forEach { (c, v) -> assertEquals(c, v, kotlin["STATUS_" + snake(c)]) }
    }

    @Test
    fun `input actions and mount values match worker_proto`() {
        val actions = enumValues("InputAction")
        assertEquals(actions["kDown"], CoreWire.INPUT_DOWN)
        assertEquals(actions["kMove"], CoreWire.INPUT_MOVE)
        assertEquals(actions["kUp"], CoreWire.INPUT_UP)
        val kinds = enumValues("MountKind")
        assertEquals(kinds["kPack"], CoreMount.KIND_PACK)
        assertEquals(kinds["kFile"], CoreMount.KIND_FILE)
        assertEquals(kinds["kFixed"], CoreMount.KIND_FIXED)
        assertEquals(kinds["kLocal"], CoreMount.KIND_LOCAL)
        val roles = enumValues("FixedRole")
        assertEquals(roles["kAsstSlot0"], CoreMount.ROLE_ASST_SLOT0)
        assertEquals(roles["kAsstSlot1"], CoreMount.ROLE_ASST_SLOT1)
        assertEquals(roles["kAsstCtl"], CoreMount.ROLE_ASST_CTL)
        assertEquals(roles["kCrashLog"], CoreMount.ROLE_CRASH_LOG)
        assertEquals(roles["kCoreLogSlot"], CoreMount.ROLE_CORE_LOG_SLOT)
    }

    @Test
    fun `writer encodes like the native Writer`() {
        val w = CoreWire.Writer().u8(7).i32(-2).str("中").bool(true)
            .mount(CoreMount(CoreMount.KIND_FILE, "/maa_vfs/a", role = 0, offset = 1, length = 2))
        val expected = byteArrayOf(
            7, -2, -1, -1, -1, 3, 0, 0, 0, -28, -72, -83, 1,
            2, 0, -1, -1, -1, -1, 10, 0, 0, 0, *"/maa_vfs/a".toByteArray(), 0, 0, 0, 0,
            1, 0, 0, 0, 0, 0, 0, 0, 2, 0, 0, 0, 0, 0, 0, 0,
        )
        assertEquals(expected.toList(), w.bytes().toList())
        assertTrue(w.fds.isEmpty())
    }

    @Test
    fun `reader decodes reply and flags truncation`() {
        val raw = CoreWire.Writer().i32(CoreWire.STATUS_OK).str("v6").i32(2).i32(5).i32(9).bytes()
        val reply = CoreWire.Reply(raw)
        assertTrue(reply.isOk)
        assertEquals("v6", reply.payload.str())
        assertEquals(listOf(5, 9), reply.payload.i32s().toList())
        assertTrue(reply.payload.ok)
        val bad = CoreWire.Reply(CoreWire.Writer().i32(0).i32(100).bytes())
        assertEquals("", bad.payload.str())
        assertTrue(!bad.payload.ok)
        assertEquals(CoreWire.STATUS_WORKER_GONE, CoreWire.Reply(ByteArray(0)).status)
    }

    @Test
    fun `main_c boot stage constants match worker_proto`() {
        val mainC = sequenceOf(
            File("src/main/native/worker/main.c"),
            File("app/src/main/native/worker/main.c"),
        ).firstOrNull { it.isFile }
        assertNotNull("worker/main.c not found", mainC)
        val text = mainC!!.readText()
        fun cMacro(name: String): Int = Regex("""#define\s+$name\s+(\d+)""")
            .find(text)?.groupValues?.get(1)?.toInt()
            ?: error("macro $name not found in main.c")
        fun protoConst(name: String): Int = Regex("""inline constexpr (?:int|size_t) $name = (\d+);""")
            .find(header)?.groupValues?.get(1)?.toInt()
            ?: error("const $name not found in worker_proto.h")

        val stages = enumValues("BootStage")
        assertEquals(protoConst("kFdStatus"), cMacro("FD_STATUS"))
        assertEquals(protoConst("kFirstFreeFd"), cMacro("FIRST_FREE_FD"))
        assertEquals(protoConst("kStatusPageSize"), cMacro("STATUS_PAGE_SIZE"))
        assertEquals(stages["kStageMain"], cMacro("STAGE_MAIN"))
        assertEquals(stages["kStageDlopenWorker"], cMacro("STAGE_DLOPEN_WORKER"))
        assertTrue(header.contains("offsetof(StatusPage, boot_stage) == ${cMacro("BOOT_STAGE_OFFSET")}"))
    }
}
