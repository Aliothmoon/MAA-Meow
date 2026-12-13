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
    fun `握手超时且未回收的现场诊断`() {
        val e = workerStartFailure(
            """{"error":"worker not ready, status=-7, step=attach_status, pid=14580, stage=dlopen_core, unreaped (state=D (disk sleep) ppid=14524 tracer=0 threads=2 wchan=wait_for_completion), stderr: partial"}"""
        )
        assertNull(e.exit)
        assertTrue(!e.environmentUnsupported)
        assertTrue(e.message!!.contains("step=attach_status"))
        assertTrue(e.message!!.contains("stage=dlopen_core"))
        assertTrue(e.message!!.contains("wchan=wait_for_completion"))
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
