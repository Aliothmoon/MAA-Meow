package com.aliothmoon.maameow.presentation.view.panel

import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.width
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.hasScrollToIndexAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipe
import androidx.compose.ui.unit.dp
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.aliothmoon.maameow.R
import com.aliothmoon.maameow.data.model.FightConfig
import com.aliothmoon.maameow.data.model.FightStageOrderChange
import com.aliothmoon.maameow.data.model.stageOrder
import com.aliothmoon.maameow.presentation.ProvideInputFocusManager
import com.aliothmoon.maameow.presentation.components.LocalPageVisible
import com.aliothmoon.maameow.presentation.view.panel.fight.FightConfigPanel
import com.aliothmoon.maameow.presentation.view.panel.fight.FightStageReorderHeader
import kotlinx.coroutines.CompletableDeferred
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class FightStageReorderTest {
    @get:Rule
    val composeRule = createAndroidComposeRule<ComponentActivity>()

    private var config by mutableStateOf(
        FightConfig(stage1 = "TEST-PRIMARY", alternateStages = listOf("", "TEST-BACKUP"), useAlternateStage = true)
    )
    private var profileId by mutableStateOf("first-profile")
    private val pageVisible = mutableStateOf(true)
    private val commits = mutableListOf<FightStageOrderChange>()

    @Test
    fun narrowSortingKeepsCancelAndDoneTogether() {
        composeRule.setContent {
            MaterialTheme {
                Box(Modifier.width(120.dp)) {
                    FightStageReorderHeader(
                        primary = "TEST-PRIMARY",
                        originalPrimary = "TEST-PRIMARY",
                        actionsEnabled = true,
                        onCancel = {},
                        onDone = {},
                    )
                }
            }
        }
        assertSameRow(resource(R.string.common_cancel), resource(R.string.common_done))
    }

    @Test
    fun draggingEmptySlotAcrossTwoRowsChangesOnlyDraftUntilDone() {
        config = config.copy(alternateStages = listOf("TEST-BACKUP", ""))
        val finishCommit = CompletableDeferred<Unit>()
        showPanel { change ->
            commits += change
            finishCommit.await()
            config = config.copy(stage1 = change.reordered.first(), alternateStages = change.reordered.drop(1))
            true
        }
        val original = config.stageOrder()
        openReorder()
        dragEmptyToPrimary()
        scrollToResource(R.string.panel_fight_stage_reorder_use_current)
        resource(R.string.panel_fight_stage_reorder_use_current).assertExists()
        composeRule.runOnIdle { assertEquals(original, config.stageOrder()) }
        resource(R.string.common_cancel).performClick()
        composeRule.runOnIdle {
            assertEquals(original, config.stageOrder())
            assertTrue(commits.isEmpty())
        }

        openReorder()
        moveEmptyUp(2)
        moveEmptyUp(1)
        scrollToResource(R.string.common_done)
        resource(R.string.common_done).performClick()
        resource(R.string.common_done).assertIsNotEnabled()
        composeRule.runOnIdle {
            assertEquals(1, commits.size)
            assertEquals(original, commits.single().original)
            assertEquals(listOf("", "TEST-PRIMARY", "TEST-BACKUP"), commits.single().reordered)
            finishCommit.complete(Unit)
        }
        resource(R.string.panel_fight_stage_reorder).assertExists()
        composeRule.runOnIdle { assertEquals(commits.single().reordered, config.stageOrder()) }
    }

    @Test
    fun swipingOnAStageRowScrollsWithoutEditingTheDraft() {
        config = config.copy(alternateStages = List(30) { "TEST-ROW-$it" })
        val original = config.stageOrder()
        showPanel { change ->
            commits += change
            true
        }
        openReorder()

        val rowName = "TEST-ROW-3"
        val list = stageList().performScrollToNode(hasText(rowName))
        val before = list.fetchSemanticsNode()
        val row = composeRule.onNodeWithText(rowName).fetchSemanticsNode().boundsInRoot
        val start = row.center - before.boundsInRoot.topLeft
        val scrollBefore = before.config[SemanticsProperties.VerticalScrollAxisRange].value()
        list.performTouchInput {
            swipe(start, Offset(start.x, (start.y - 140.dp.toPx()).coerceAtLeast(0f)), durationMillis = 160)
        }
        val scrollAfter = list.fetchSemanticsNode().config[SemanticsProperties.VerticalScrollAxisRange].value()
        assertTrue(scrollAfter > scrollBefore)

        scrollToResource(R.string.common_done)
        resource(R.string.common_done).performClick()
        composeRule.runOnIdle {
            assertTrue(commits.isEmpty())
            assertEquals(original, config.stageOrder())
        }
    }

    @Test
    fun backProfileVisibilityAndExternalOrderDiscardTheDraft() {
        showPanel {
            commits += it
            false
        }
        openReorder()
        moveEmptyToPrimary()
        composeRule.runOnUiThread { composeRule.activity.onBackPressedDispatcher.onBackPressed() }
        resource(R.string.common_done).assertDoesNotExist()

        openReorder()
        moveEmptyToPrimary()
        composeRule.runOnIdle { profileId = "second-profile" }
        resource(R.string.common_done).assertDoesNotExist()

        openReorder()
        moveEmptyToPrimary()
        composeRule.runOnIdle { pageVisible.value = false }
        resource(R.string.common_done).assertDoesNotExist()
        composeRule.runOnIdle { pageVisible.value = true }

        openReorder()
        moveEmptyToPrimary()
        composeRule.runOnIdle { config = config.copy(stage1 = "EXTERNAL") }
        resource(R.string.panel_fight_stage_reorder_conflict).assertExists()
        resource(R.string.common_done).assertDoesNotExist()
        composeRule.runOnIdle {
            assertTrue(commits.isEmpty())
            assertEquals("EXTERNAL", config.stage1)
        }
    }

    private fun showPanel(commit: suspend (FightStageOrderChange) -> Boolean) {
        composeRule.setContent {
            MaterialTheme {
                CompositionLocalProvider(LocalPageVisible provides pageVisible) {
                    ProvideInputFocusManager {
                        FightConfigPanel(
                            config = config,
                            clientType = "Official",
                            onConfigChange = { config = it },
                            profileId = profileId,
                            nodeId = "node",
                            onStageOrderCommit = commit,
                            modifier = Modifier.width(260.dp),
                        )
                    }
                }
            }
        }
    }

    private fun openReorder() {
        val title = composeRule.activity.getString(R.string.panel_fight_stage_reorder)
        stageList().performScrollToNode(hasText(title))
        resource(R.string.panel_fight_stage_reorder).performClick()
    }

    private fun stageList() = composeRule.onAllNodes(
        hasScrollToIndexAction() and SemanticsMatcher.keyIsDefined(SemanticsProperties.VerticalScrollAxisRange)
    )[0]

    private fun scrollToResource(id: Int) {
        stageList().performScrollToNode(hasText(composeRule.activity.getString(id)))
    }

    private fun dragEmptyToPrimary() {
        val emptyName = composeRule.activity.getString(R.string.panel_fight_stage_reset_current)
        val list = stageList().performScrollToNode(hasText(emptyName))
        val origin = list.fetchSemanticsNode().boundsInRoot.topLeft
        val start = composeRule.onNodeWithText(emptyName).fetchSemanticsNode().boundsInRoot.center - origin
        val target = composeRule.onNodeWithText("TEST-PRIMARY").fetchSemanticsNode().boundsInRoot.center - origin
        list.performTouchInput {
            down(start)
            moveTo(start, delayMillis = viewConfiguration.longPressTimeoutMillis + 50)
            repeat(12) { step ->
                moveTo(start + (target - start) * ((step + 1) / 12f), delayMillis = 32)
            }
            up()
        }
    }

    private fun moveEmptyToPrimary() = moveEmptyUp(1)

    private fun moveEmptyUp(index: Int) {
        val context = composeRule.activity
        val emptyName = context.getString(R.string.panel_fight_stage_reset_current)
        val label = context.getString(
            R.string.panel_fight_stage_reorder_move_up,
            context.getString(R.string.panel_fight_alternate_stage_label, index),
            emptyName,
        )
        stageList().performScrollToNode(hasText(emptyName))
        val actions = composeRule.onNodeWithText(emptyName).fetchSemanticsNode().config[SemanticsActions.CustomActions]
        composeRule.runOnIdle { assertTrue(actions.single { it.label == label }.action()) }
    }

    private fun assertSameRow(first: SemanticsNodeInteraction, second: SemanticsNodeInteraction) {
        val firstBounds = first.fetchSemanticsNode().boundsInRoot
        val secondBounds = second.fetchSemanticsNode().boundsInRoot
        assertEquals(firstBounds.center.y, secondBounds.center.y, 1f)
        assertTrue(firstBounds.right <= secondBounds.left)
    }

    private fun resource(id: Int) = composeRule.onNodeWithText(composeRule.activity.getString(id))
}
