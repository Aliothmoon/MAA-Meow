package com.aliothmoon.maameow.core

import com.aliothmoon.maameow.domain.models.WorkerExit
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class WorkerStartFailureTest {

    @Test
    fun `带退出状态的详情`() {
        val e = workerStartFailure(
            """{"error":"worker not ready, status=-100, exit 91, stderr: InstallHooks: shadowhook_init rc=12","signaled":false,"value":91,"reason":0}"""
        )
        assertEquals(WorkerExit(signaled = false, value = 91, reason = 0), e.exit)
        assertTrue(e.environmentUnsupported)
        assertTrue(e.message!!.contains("shadowhook_init rc=12"))
    }

    @Test
    fun `没等到退出时只有 error`() {
        val e = workerStartFailure("""{"error":"posix_spawn: Permission denied"}""")
        assertNull(e.exit)
        assertTrue(e.message!!.endsWith("posix_spawn: Permission denied"))
    }

    @Test
    fun `解析不了或没有详情`() {
        assertTrue(workerStartFailure("not json").message!!.endsWith("not json"))
        assertNull(workerStartFailure("not json").exit)
        assertTrue(workerStartFailure(null).message!!.endsWith("no detail"))
    }
}
