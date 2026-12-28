package com.aliothmoon.maameow.data.resource

import com.aliothmoon.maameow.data.preferences.AppSettingsManager
import com.aliothmoon.maameow.data.preferences.TaskChainState
import com.aliothmoon.maameow.domain.models.GameMetadataKey
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.justRun
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestCoroutineScheduler
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.time.Duration.Companion.seconds

@OptIn(ExperimentalCoroutinesApi::class)
class GameMetadataLoaderTest {

    private val revision = MutableStateFlow(0)
    private val clientFlow = MutableStateFlow("Official")
    private val languageFlow = MutableStateFlow("zh-cn")

    private val resourceDataManager = mockk<ResourceDataManager> {
        coEvery { load(any(), any(), any()) } returns Unit
    }
    private val itemHelper = mockk<ItemHelper> { every { load(any()) } returns true }
    private val activityManager = mockk<ActivityManager> { justRun { load(any(), any()) } }
    private val hotUpdateRevision = MutableStateFlow(0)
    private val hotUpdateSync = mockk<HotUpdateSync> {
        every { revision } returns hotUpdateRevision
        every { stageActivity() } returns STAGE_JSON
    }
    private val fileSystem = mockk<MaaFileSystem> {
        every { this@mockk.revision } returns this@GameMetadataLoaderTest.revision
    }
    private val chainState = mockk<TaskChainState> {
        every { isLoaded } returns MutableStateFlow(true)
        every { clientTypeFlow } returns clientFlow
    }
    private val appSettings = mockk<AppSettingsManager> {
        every { displayLanguageFlow } returns languageFlow
    }

    private val iconLoader = mockk<ItemIconLoader>(relaxed = true)

    private fun loader(scope: CoroutineScope) = GameMetadataLoader(
        resourceDataManager, itemHelper, activityManager, hotUpdateSync, fileSystem,
        chainState, appSettings, scope, templateImageLoaders = listOf(iconLoader),
    ).also { it.start() }

    private fun TestScope.startLoader() = loader(backgroundScope).also { runCurrent() }

    private fun readyOf(client: String, language: String = "zh-cn", revision: Int = 0) =
        GameMetadataLoader.State.Ready(GameMetadataKey(client, language, revision))

    @Test
    fun loadsImmediatelyOnStartWithoutExtractionGate() = runTest {
        val loader = startLoader()

        coVerify(exactly = 1) { resourceDataManager.load("Official", "zh-cn", 0) }
        verify(exactly = 1) { itemHelper.load("Official") }
        assertEquals(readyOf("Official"), loader.state.value)
    }

    @Test
    fun baseOnlyClientsShareOneProfile() = runTest {
        startLoader()

        clientFlow.value = "Bilibili"
        runCurrent()

        coVerify(exactly = 1) { resourceDataManager.load(any(), any(), any()) }
        verify(exactly = 1) { activityManager.load("Official", STAGE_JSON) }

        clientFlow.value = "YoStarEN"
        runCurrent()

        coVerify(exactly = 1) { resourceDataManager.load("YoStarEN", "zh-cn", 0) }
        verify(exactly = 1) { activityManager.load("YoStarEN", STAGE_JSON) }
        verify(exactly = 1) { itemHelper.load("Official") }
        verify(exactly = 1) { itemHelper.load("YoStarEN") }
    }

    @Test
    fun hotUpdateReloadsActivityWithoutRereadingItems() = runTest {
        val loader = startLoader()

        hotUpdateRevision.value = 1
        runCurrent()

        verify(exactly = 2) { activityManager.load("Official", STAGE_JSON) }
        verify(exactly = 1) { itemHelper.load("Official") }
        assertEquals(
            GameMetadataLoader.State.Ready(GameMetadataKey("Official", "zh-cn", 0, 1)),
            loader.state.value,
        )
    }

    @Test
    fun failedItemsLoadIsRetriedOnNextKey() = runTest {
        every { itemHelper.load("Official") } returnsMany listOf(false, true)
        startLoader()

        languageFlow.value = "en-us"
        runCurrent()

        verify(exactly = 2) { itemHelper.load("Official") }
    }

    @Test
    fun switchingBackAfterFailedClientLoadRestoresThePreviousIndex() = runTest {
        every { itemHelper.load("YoStarEN") } returns false
        startLoader()
        clientFlow.value = "YoStarEN"
        runCurrent()
        clientFlow.value = "Official"
        runCurrent()
        verify(exactly = 1) { itemHelper.load("YoStarEN") }
        verify(exactly = 2) { itemHelper.load("Official") }
    }

    @Test
    fun languageSwitchSkipsItemsButResourceRevisionReloadsThem() = runTest {
        startLoader()

        languageFlow.value = "en-us"
        runCurrent()

        coVerify(exactly = 1) { resourceDataManager.load("Official", "en-us", 0) }
        verify(exactly = 1) { itemHelper.load("Official") }

        revision.value = 1
        runCurrent()

        coVerify(exactly = 1) { resourceDataManager.load("Official", "en-us", 1) }
        verify(exactly = 2) { itemHelper.load("Official") }
    }

    @Test
    fun packReloadInvalidatesMissingIcons() = runTest {
        startLoader()
        verify(exactly = 1) { iconLoader.invalidateMissing() }

        revision.value = 1
        runCurrent()

        verify(exactly = 2) { iconLoader.invalidateMissing() }
    }

    @Test
    fun hotUpdateInvalidatesMissingIcons() = runTest {
        startLoader()

        hotUpdateRevision.value = 1
        runCurrent()

        verify(exactly = 2) { iconLoader.invalidateMissing() }
    }

    @Test
    fun awaitCurrentWaitsForTheLatestProfile() = runTest {
        val gate = CompletableDeferred<Unit>()
        coEvery { resourceDataManager.load("Official", any(), any()) } coAnswers { gate.await() }
        val loader = startLoader()

        clientFlow.value = "YoStarJP"
        val ready = async { loader.awaitCurrent(5.seconds) }
        runCurrent()
        assertFalse(ready.isCompleted)

        gate.complete(Unit)
        runCurrent()

        assertTrue(ready.await())
        assertEquals(readyOf("YoStarJP"), loader.state.value)
    }

    @Test
    fun awaitCurrentSeesSwitchBeforeLoaderDoes() = runTest {
        val loaderScheduler = TestCoroutineScheduler()
        val loaderScope = CoroutineScope(StandardTestDispatcher(loaderScheduler) + Job())
        val loader = loader(loaderScope)
        loaderScheduler.runCurrent()
        assertEquals(readyOf("Official"), loader.state.value)

        clientFlow.value = "YoStarJP"
        val ready = async { loader.awaitCurrent(5.seconds) }
        runCurrent()
        assertFalse(ready.isCompleted)

        loaderScheduler.runCurrent()
        runCurrent()

        assertTrue(ready.await())
        assertEquals(readyOf("YoStarJP"), loader.state.value)
        loaderScope.cancel()
    }

    @Test
    fun failedProfileFailsFastInsteadOfTimingOut() = runTest {
        coEvery { resourceDataManager.load("Official", any(), any()) } throws IllegalStateException("boom")
        val loader = startLoader()
        assertTrue(loader.state.value is GameMetadataLoader.State.Failed)

        assertFalse(loader.awaitCurrent(30.seconds))

        assertEquals(0L, currentTime)
        coVerify(exactly = 2) { resourceDataManager.load("Official", any(), any()) }
    }

    @Test
    fun awaitCurrentRetriesFailedProfile() = runTest {
        var calls = 0
        coEvery { resourceDataManager.load("Official", any(), any()) } coAnswers {
            if (++calls == 1) throw IllegalStateException("boom")
        }
        val loader = startLoader()
        assertTrue(loader.state.value is GameMetadataLoader.State.Failed)

        assertTrue(loader.awaitCurrent(5.seconds))
        assertEquals(readyOf("Official"), loader.state.value)
    }

    @Test
    fun failedRoundDoesNotStopLaterProfiles() = runTest {
        coEvery { resourceDataManager.load("Official", any(), any()) } throws IllegalStateException("boom")
        val loader = startLoader()

        clientFlow.value = "YoStarKR"
        runCurrent()

        assertEquals(readyOf("YoStarKR"), loader.state.value)
    }

    @Test
    fun activityStillSwitchesWhenTablesFail() = runTest {
        coEvery { resourceDataManager.load("YoStarJP", any(), any()) } throws IllegalStateException("boom")
        val loader = startLoader()

        clientFlow.value = "YoStarJP"
        runCurrent()

        verify { activityManager.load("YoStarJP", STAGE_JSON) }
        assertTrue(loader.state.value is GameMetadataLoader.State.Failed)
    }

    @Test
    fun activityFailureDoesNotFailMetadata() = runTest {
        every { activityManager.load(any(), any()) } throws IllegalStateException("bad json")
        val loader = startLoader()

        assertEquals(readyOf("Official"), loader.state.value)
    }

    private companion object {
        const val STAGE_JSON = "{}"
    }
}
