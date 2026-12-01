package com.aliothmoon.maameow.overlay

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.aliothmoon.maameow.R
import com.aliothmoon.maameow.domain.state.MaaExecutionState
import com.aliothmoon.maameow.theme.MaaMotion


@Composable
fun FloatBall(
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    runningState: MaaExecutionState = MaaExecutionState.IDLE,
    countdownSeconds: Int? = null,
) {
    val safeCountdownSeconds = countdownSeconds?.takeIf { it > 0 }
    val isCountdown = safeCountdownSeconds != null
    val countdownText = safeCountdownSeconds?.toString().orEmpty()

    val targetColor = when {
        isCountdown -> Color(0xFFFFA726)
        runningState == MaaExecutionState.RUNNING -> Color(0xFF4CAF50) // 绿色 - 运行中
        runningState == MaaExecutionState.STOPPING -> Color(0xFFFFA726) // 橙色 - 停止中
        runningState == MaaExecutionState.ERROR -> Color(0xFFE53935) // 红色 - 错误
        else -> MaterialTheme.colorScheme.primary // IDLE, STARTING 等使用默认主题色
    }

    val baseColor by animateColorAsState(
        targetValue = targetColor.copy(alpha = 0.85f),
        animationSpec = tween(MaaMotion.Medium),
    )

    // 空闲态底色是主色，深色主题下白字看不清
    val idle = !isCountdown && runningState !in setOf(
        MaaExecutionState.RUNNING, MaaExecutionState.STOPPING, MaaExecutionState.ERROR,
    )
    val textColor = if (idle) MaterialTheme.colorScheme.onPrimary else Color.White

    val pulsing = runningState == MaaExecutionState.RUNNING || isCountdown
    val breathingAlpha = if (pulsing) {
        rememberInfiniteTransition(label = "floatBallPulse").animateFloat(
            initialValue = 1f,
            targetValue = 0.6f,
            animationSpec = infiniteRepeatable(
                animation = tween(800, easing = LinearEasing),
                repeatMode = RepeatMode.Reverse,
            ),
            label = "floatBallAlpha",
        )
    } else {
        null
    }

    val stateDescription = stringResource(
        when (runningState) {
            MaaExecutionState.IDLE -> R.string.overlay_floatball_state_idle
            MaaExecutionState.STARTING -> R.string.overlay_floatball_state_starting
            MaaExecutionState.RUNNING -> R.string.overlay_floatball_state_running
            MaaExecutionState.STOPPING -> R.string.overlay_floatball_state_stopping
            MaaExecutionState.ERROR -> R.string.overlay_floatball_state_error
        }
    )
    val semanticsDescription = if (isCountdown) {
        stringResource(R.string.overlay_floatball_countdown_desc, countdownText)
    } else {
        stateDescription
    }

    Surface(
        modifier = modifier
            .size(32.dp)
            .clip(CircleShape)
            .border(1.dp, textColor.copy(alpha = 0.15f), CircleShape)
            .graphicsLayer { alpha = breathingAlpha?.value ?: 1f }
            .semantics {
                contentDescription = semanticsDescription
            },
        shape = CircleShape,
        color = baseColor,
        shadowElevation = 8.dp,
        tonalElevation = 4.dp,
        onClick = onClick
    ) {
        Box(
            modifier = Modifier.fillMaxSize(),
            contentAlignment = Alignment.Center
        ) {
            if (isCountdown) {
                Text(
                    text = countdownText,
                    color = textColor,
                    style = MaterialTheme.typography.labelMedium,
                    fontWeight = FontWeight.Bold,
                    maxLines = 1,
                    overflow = TextOverflow.Clip,
                )
            } else {
                Icon(
                    imageVector = when (runningState) {
                        MaaExecutionState.RUNNING -> Icons.Filled.PlayArrow
                        MaaExecutionState.ERROR -> Icons.Filled.Warning
                        else -> Icons.Filled.Check
                    },
                    contentDescription = stateDescription,
                    tint = textColor,
                    modifier = Modifier.size(16.dp)
                )
            }
        }
    }
}
