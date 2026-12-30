package com.aliothmoon.maameow.data.preferences

import android.content.Context
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Test
import java.nio.file.Files

class OrchestrationStoreTest {

    private fun storeIn(dir: java.io.File): OrchestrationStore {
        val context = mockk<Context> { every { filesDir } returns dir }
        return OrchestrationStore(context)
    }

    @Test
    fun importOrchestrations_persistsAndReloads() = runBlocking {
        val dir = Files.createTempDirectory("orchestration-store-test").toFile()
        try {
            val orchestration = Orchestration(
                id = "orchestration-1",
                name = "Daily",
                steps = listOf(
                    OrchestrationStep(id = "step-1", profileId = "profile-1"),
                    OrchestrationStep(id = "step-2", profileId = "profile-2"),
                    OrchestrationStep(id = "step-3", profileId = "profile-1"),
                ),
            )
            val first = storeIn(dir)
            withTimeout(5_000) { first.isLoaded.first { it } }
            first.importOrchestrations(listOf(orchestration))

            assertEquals(listOf(orchestration), first.orchestrations.value)
            val reloaded = storeIn(dir)
            withTimeout(5_000) { reloaded.isLoaded.first { it } }
            assertEquals(listOf(orchestration), reloaded.orchestrations.value)
        } finally {
            dir.deleteRecursively()
        }
    }
}
