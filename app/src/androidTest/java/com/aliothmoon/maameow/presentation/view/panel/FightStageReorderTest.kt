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
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.hasScrollToIndexAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.unit.dp
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.aliothmoon.maameow.R
import com.aliothmoon.maameow.data.model.FightConfig
import com.aliothmoon.maameow.data.model.FightStageOrderChange
import com.aliothmoon.maameow.data.model.stageOrder
import com.aliothmoon.maameow.presentation.ProvideInputFocusManager
import com.aliothmoon.maameow.presentation.components.LocalPageVisible
import com.aliothmoon.maameow.presentation.view.panel.fight.FightConfigPanel
import com.aliothmoon.maameow.presentation.view.panel.fight.FightStageReorderList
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
    fun narrowSortingKeepsBothButtonPairsTogether() {
        composeRule.setContent {
            MaterialTheme {
                Box(Modifier.width(120.dp)) {
                    FightStageReorderList(
                        order = listOf("TEST-PRIMARY", ""),
                        originalPrimary = "TEST-PRIMARY",
                        stageGroups = emptyList(),
                        resolveStage = { it },
                        submitting = false,
                        onMove = { _, _ -> },
                        onCancel = {},
                        onDone = {},
                    )
                }
            }
        }
        assertSameRow(resource(R.string.common_cancel), resource(R.string.common_done))
        assertSameRow(moveEmpty(R.string.panel_fight_stage_reorder_move_up), moveEmpty(R.string.panel_fight_stage_reorder_move_down))
        resource(R.string.panel_fight_stage_reset_current).assertExists()
    }

    @Test
    fun emptySlotChangesOnlyDraftUntilDoneAndCannotSubmitTwice() {
        val finishCommit = CompletableDeferred<Unit>()
        showPanel { change ->
            commits += change
            finishCommit.await()
            config = config.copy(stage1 = change.reordered.first(), alternateStages = change.reordered.drop(1))
            true
        }
        val original = config.stageOrder()
        openReorder()
        moveEmptyToPrimary()
        resource(R.string.panel_fight_stage_reorder_use_current).assertExists()
        composeRule.runOnIdle { assertEquals(original, config.stageOrder()) }
        resource(R.string.common_cancel).performClick()
        composeRule.runOnIdle {
            assertEquals(original, config.stageOrder())
            assertTrue(commits.isEmpty())
        }

        openReorder()
        moveEmptyToPrimary()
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
        composeRule.onAllNodes(
            hasScrollToIndexAction() and SemanticsMatcher.keyIsDefined(SemanticsProperties.VerticalScrollAxisRange)
        )[0].performScrollToNode(hasText(title))
        resource(R.string.panel_fight_stage_reorder).performClick()
    }

    private fun moveEmptyToPrimary() {
        moveEmpty(R.string.panel_fight_stage_reorder_move_up).performClick()
    }

    private fun moveEmpty(action: Int): SemanticsNodeInteraction {
        val context = composeRule.activity
        val description = context.getString(
            action,
            context.getString(R.string.panel_fight_alternate_stage_label, 1),
            context.getString(R.string.panel_fight_stage_reset_current),
        )
        return composeRule.onNodeWithContentDescription(description)
    }

    private fun assertSameRow(first: SemanticsNodeInteraction, second: SemanticsNodeInteraction) {
        val firstBounds = first.fetchSemanticsNode().boundsInRoot
        val secondBounds = second.fetchSemanticsNode().boundsInRoot
        assertEquals(firstBounds.center.y, secondBounds.center.y, 1f)
        assertTrue(firstBounds.right <= secondBounds.left)
    }

    private fun resource(id: Int) = composeRule.onNodeWithText(composeRule.activity.getString(id))
}
