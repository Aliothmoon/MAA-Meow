package com.aliothmoon.maameow.presentation.viewmodel

import com.aliothmoon.maameow.data.preferences.LabSettingsManager
import com.aliothmoon.maameow.data.repository.FakePreferencesDataStore
import com.aliothmoon.maameow.domain.models.LabFeature
import com.aliothmoon.maameow.domain.models.LabFeatures
import io.mockk.clearMocks
import io.mockk.every
import io.mockk.mockkObject
import io.mockk.unmockkObject
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.AfterClass
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.BeforeClass
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class LabSettingsViewModelTest {

    private val testDispatcher = StandardTestDispatcher()
    private val featureA = LabFeature(id = "flag_a", titleRes = 1, descriptionRes = 2)
    private val featureB = LabFeature(id = "flag_b", titleRes = 3, descriptionRes = 4)

    @Before
    fun setUp() {
        clearMocks(LabFeatures)
        Dispatchers.setMain(testDispatcher)
    }

    @After
    fun tearDown() {
        Dispatchers.resetMain()
    }

    @Test
    fun togglesAndResetsApplicableFeatures() = runTest(testDispatcher) {
        every { LabFeatures.all } returns listOf(featureA, featureB)
        val manager = LabSettingsManager(FakePreferencesDataStore())
        manager.awaitLoaded()

        val vm = LabSettingsViewModel(manager)
        val job = backgroundScope.launch { vm.items.collect {} }
        advanceUntilIdle()

        assertEquals(listOf(false, false), vm.items.value.map { it.enabled })

        vm.setEnabled(featureA, true)
        advanceUntilIdle()

        assertEquals(listOf(true, false), vm.items.value.map { it.enabled })

        vm.resetAll()
        advanceUntilIdle()

        assertEquals(listOf(false, false), vm.items.value.map { it.enabled })

        job.cancel()
    }

    @Test
    fun inapplicableFeatureIsListedButCannotBeEnabled() = runTest(testDispatcher) {
        val inapplicable = LabFeature(id = "flag_c", titleRes = 5, descriptionRes = 6, applicable = { false })
        every { LabFeatures.all } returns listOf(featureA, inapplicable)
        val manager = LabSettingsManager(FakePreferencesDataStore())
        manager.awaitLoaded()

        val vm = LabSettingsViewModel(manager)
        val job = backgroundScope.launch { vm.items.collect {} }
        advanceUntilIdle()

        assertEquals(listOf(true, false), vm.items.value.map { it.applicable })

        vm.setEnabled(inapplicable, true)
        advanceUntilIdle()

        assertEquals(listOf(false, false), vm.items.value.map { it.enabled })

        job.cancel()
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
