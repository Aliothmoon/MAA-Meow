package com.aliothmoon.maameow.data.preferences

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import com.aliothmoon.maameow.data.repository.FakePreferencesDataStore
import com.aliothmoon.maameow.domain.models.LabFeature
import com.aliothmoon.maameow.domain.models.LabFeatures
import io.mockk.clearMocks
import io.mockk.every
import io.mockk.mockkObject
import io.mockk.unmockkObject
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.runBlocking
import org.junit.AfterClass
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.BeforeClass
import org.junit.Test

class LabSettingsManagerTest {

    private var xiaomiDevice = false

    private val xiaomiFeature = LabFeature(
        id = "hyperos_dim_keep_alive",
        titleRes = 1,
        descriptionRes = 2,
        syncToRemote = false,
        applicable = { xiaomiDevice },
    )
    private val remoteFeature = LabFeature(
        id = "remote_experiment",
        titleRes = 3,
        descriptionRes = 4,
        syncToRemote = true,
    )
    private val silentTelemetryFeature = LabFeature(
        id = "local_only_no_telemetry",
        titleRes = 5,
        descriptionRes = 6,
        syncToRemote = false,
        telemetryEnabled = false,
    )

    @Before
    fun setUp() {
        clearMocks(LabFeatures)
        xiaomiDevice = false
    }

    @Test
    fun registeredFeaturesHaveUniqueIds() {
        val ids = LabFeatures.all.map { it.id }
        assertEquals(ids.size, ids.toSet().size)
    }

    @Test(expected = IllegalArgumentException::class)
    fun invalidFeatureIdIsRejected() {
        LabFeature(id = "Invalid-Id", titleRes = 1, descriptionRes = 2)
    }

    @Test
    fun coldStartAwaitLoadedFiltersInapplicableAndRetiredIds() = runBlocking {
        every { LabFeatures.all } returns listOf(xiaomiFeature, remoteFeature)
        val backing = FakePreferencesDataStore()
        backing.edit {
            it[LabSettingsManager.ENABLED_IDS_KEY] = setOf(
                xiaomiFeature.id,
                remoteFeature.id,
                "retired_flag",
            )
        }
        val gate = CompletableDeferred<Unit>()
        val delayedStore = object : DataStore<Preferences> by backing {
            override val data = flow {
                gate.await()
                emitAll(backing.data)
            }
        }

        val manager = LabSettingsManager(delayedStore)
        val ready = async { manager.awaitLoaded() }
        assertFalse(ready.isCompleted)

        gate.complete(Unit)
        ready.await()

        assertEquals(listOf(remoteFeature), manager.applicableFeatures)
        assertEquals(setOf(remoteFeature.id), manager.enabledIds.value)
        assertEquals(setOf(remoteFeature.id), manager.remoteEnabledIds.value)
        assertFalse(manager.isEnabled(xiaomiFeature))
        assertTrue(manager.isEnabled(remoteFeature))
        assertEquals(mapOf(remoteFeature to true), manager.states())
    }

    @Test
    fun inapplicableFeatureIsHiddenAndCannotBeEnabled() = runBlocking {
        every { LabFeatures.all } returns listOf(xiaomiFeature)
        val store = FakePreferencesDataStore()
        val manager = LabSettingsManager(store)
        manager.awaitLoaded()

        assertTrue(manager.applicableFeatures.isEmpty())
        manager.setEnabled(xiaomiFeature, true)

        assertFalse(manager.isEnabled(xiaomiFeature))
        assertTrue(manager.enabledIds.value.isEmpty())
        assertTrue(manager.states().isEmpty())
        assertEquals(0, store.editCount.get())
    }

    @Test
    fun togglingUpdatesStatesRemoteIdsAndResetAllClearsStore() = runBlocking {
        xiaomiDevice = true
        every { LabFeatures.all } returns listOf(xiaomiFeature, remoteFeature, silentTelemetryFeature)
        val store = FakePreferencesDataStore()
        val manager = LabSettingsManager(store)
        manager.awaitLoaded()

        assertEquals(
            linkedMapOf(
                xiaomiFeature to false,
                remoteFeature to false,
                silentTelemetryFeature to false,
            ),
            manager.states(),
        )

        manager.setEnabled(xiaomiFeature, true)
        manager.setEnabled(remoteFeature, true)
        manager.setEnabled(silentTelemetryFeature, true)

        assertTrue(manager.isEnabled(xiaomiFeature))
        assertEquals(setOf(remoteFeature.id), manager.remoteEnabledIds.value)
        assertEquals(
            linkedMapOf(
                xiaomiFeature to true,
                remoteFeature to true,
                silentTelemetryFeature to true,
            ),
            manager.states(),
        )

        manager.resetAll()
        assertTrue(manager.enabledIds.value.isEmpty())
        assertTrue(manager.remoteEnabledIds.value.isEmpty())
        assertEquals(
            linkedMapOf(
                xiaomiFeature to false,
                remoteFeature to false,
                silentTelemetryFeature to false,
            ),
            manager.states(),
        )
    }

    companion object {
        @JvmStatic
        @BeforeClass
        fun mockObjects() = mockkObject(LabFeatures)

        @JvmStatic
        @AfterClass
        fun unmockObjects() = unmockkObject(LabFeatures)
    }
}
