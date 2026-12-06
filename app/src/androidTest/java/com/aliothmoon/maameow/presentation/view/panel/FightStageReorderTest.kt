package com.aliothmoon.maameow.presentation.view.panel

import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.width
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasScrollToIndexAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.unit.dp
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.aliothmoon.maameow.data.model.FightConfig
import com.aliothmoon.maameow.data.model.moveStage
import com.aliothmoon.maameow.data.model.stageOrder
import com.aliothmoon.maameow.presentation.ProvideInputFocusManager
import com.aliothmoon.maameow.presentation.view.panel.fight.FightConfigPanel
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class FightStageReorderTest {
    @get:Rule
    val composeRule = createAndroidComposeRule<ComponentActivity>()

    @Test
    fun handleDragMovesTheExistingSelectionRowOnceOnRelease() {
        val original = listOf("TEST-PRIMARY", "TEST-BACKUP", "TEST-LAST")
        var config by mutableStateOf(
            FightConfig(stage1 = original.first(), alternateStages = original.drop(1), useAlternateStage = true)
        )
        var writes = 0
        composeRule.setContent {
            MaterialTheme {
                ProvideInputFocusManager {
                    FightConfigPanel(
                        config = config,
                        clientType = "Official",
                        onConfigChange = { config = it },
                        onStageMove = { order, from, to ->
                            writes++
                            config = config.moveStage(order, from, to)
                        },
                        modifier = Modifier.width(260.dp),
                    )
                }
            }
        }

        val lastStage = hasText("TEST-LAST") and hasClickAction()
        val primaryStage = hasText("TEST-PRIMARY") and hasClickAction()
        val list = composeRule.onAllNodes(
            hasScrollToIndexAction() and SemanticsMatcher.keyIsDefined(SemanticsProperties.VerticalScrollAxisRange)
        )[0].performScrollToNode(lastStage)
        val origin = list.fetchSemanticsNode().boundsInRoot.topLeft
        val lastBounds = composeRule.onNode(lastStage).fetchSemanticsNode().boundsInRoot
        val target = composeRule.onNode(primaryStage).fetchSemanticsNode().boundsInRoot.center - origin

        list.performTouchInput {
            // 把手在行首，宽 32dp
            val start = Offset(lastBounds.left + 16.dp.toPx(), lastBounds.center.y) - origin
            down(start)
            repeat(12) { step ->
                moveTo(start + (target - start) * ((step + 1) / 12f), delayMillis = 32)
            }
        }
        composeRule.runOnIdle {
            assertEquals(0, writes)
            assertEquals(original, config.stageOrder())
        }

        list.performTouchInput { up() }
        composeRule.runOnIdle {
            assertEquals(1, writes)
            assertEquals(listOf("TEST-LAST", "TEST-PRIMARY", "TEST-BACKUP"), config.stageOrder())
        }
    }
}
