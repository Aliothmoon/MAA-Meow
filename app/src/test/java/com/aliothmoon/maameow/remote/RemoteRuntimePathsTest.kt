package com.aliothmoon.maameow.remote

import com.aliothmoon.maameow.remote.recovery.RecoveryPaths
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Test
import java.io.File

class RemoteRuntimePathsTest {

    @Test
    fun runtimeDirs_isolateReleaseAndDev_andNeverCollideWithRecovery() {
        val packages = listOf("com.aliothmoon.maameow", "com.aliothmoon.maameow.dev")
        for (pkg in packages) {
            val runtime = File(RemoteRuntimePaths.runtimeDirFor(pkg))
            val recovery = RecoveryPaths.recoveryDir(pkg)

            assertNotEquals(runtime.path, recovery.path)
            assertFalse(recovery.path.startsWith(runtime.path + File.separator))
            assertFalse(runtime.path.startsWith(recovery.path + File.separator))
        }

        assertEquals(
            File("/data/local/tmp/maameow_runtime/root_launch_debug.log"),
            RemoteRuntimePaths.bootLogFile("root_launch_debug.log", "com.aliothmoon.maameow"),
        )
        assertEquals(
            File("/data/local/tmp/maameow_runtime_dev/shizuku_launch_debug.log"),
            RemoteRuntimePaths.bootLogFile("shizuku_launch_debug.log", "com.aliothmoon.maameow.dev"),
        )
    }
}
