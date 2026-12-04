package com.aliothmoon.maameow.presentation.onboarding

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performTouchInput
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.aliothmoon.maameow.R
import com.aliothmoon.maameow.presentation.components.LocalPageVisible
import com.aliothmoon.maameow.theme.LocalReduceMotion
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class OnboardingOverlayTouchTest {
    @get:Rule
    val composeRule = createComposeRule()

    private var nextLabel = ""
    private var skipLabel = ""
    private var welcomeTitle = ""

    @Test
    fun nextButtonHandlesTapWithMicroMove() {
        val state = OnboardingState().apply { start(skippable = true) }
        setOverlayContent(state)

        composeRule.onNodeWithText(nextLabel).performTouchInput {
            down(center)
            moveBy(Offset(0.5f, 0.5f))
            up()
        }

        composeRule.runOnIdle {
            assertEquals(1, state.stepIndex)
        }
    }

    @Test
    fun skipButtonHandlesTapWithMicroMove() {
        val state = OnboardingState().apply { start(skippable = true) }
        setOverlayContent(state)

        composeRule.onNodeWithText(skipLabel).performTouchInput {
            down(center)
            moveBy(Offset(0.5f, 0.5f))
            up()
        }

        composeRule.runOnIdle {
            assertFalse(state.active)
        }
    }

    @Test
    fun scrimAndCardBlankAreaBlockUnderlyingClicks() {
        val state = OnboardingState().apply { start(skippable = true) }
        var underlyingClicks = 0
        setOverlayContent(state, onUnderlyingClick = { underlyingClicks++ })

        // 点遮罩区域（左上角，远离居中卡片）
        composeRule.onNodeWithTag("root").performTouchInput {
            down(Offset(10f, 10f))
            up()
        }
        // 点卡片非按钮空白处（标题区域）
        composeRule.onNodeWithText(welcomeTitle).performTouchInput {
            down(center)
            up()
        }

        composeRule.runOnIdle {
            assertEquals(0, underlyingClicks)
        }
    }

    private fun setOverlayContent(
        state: OnboardingState,
        onUnderlyingClick: () -> Unit = {},
    ) {
        composeRule.setContent {
            nextLabel = stringResource(R.string.onboarding_next)
            skipLabel = stringResource(R.string.onboarding_skip)
            welcomeTitle = stringResource(R.string.onboarding_welcome_title)
            MaterialTheme {
                CompositionLocalProvider(
                    LocalReduceMotion provides true,
                    // 停掉用户协议流光文字的无限动画，避免 Compose 测试时钟一直等待动画空闲
                    LocalPageVisible provides remember { mutableStateOf(false) },
                ) {
                    Box(
                        modifier = Modifier
                            .fillMaxSize()
                            .testTag("root"),
                    ) {
                        Box(
                            modifier = Modifier
                                .fillMaxSize()
                                .clickable { onUnderlyingClick() },
                        )
                        OnboardingOverlay(
                            state = state,
                            onRequestTab = {},
                        )
                    }
                }
            }
        }
        composeRule.waitForIdle()
    }
}
