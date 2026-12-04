package com.aliothmoon.maameow.presentation.view.background

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.EnterTransition
import androidx.compose.animation.ExitTransition
import androidx.compose.animation.SizeTransform
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.snap
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.displayCutout
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.systemGestureExclusion
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Keyboard
import androidx.compose.material.icons.rounded.CloseFullscreen
import androidx.compose.material.icons.rounded.KeyboardArrowUp
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.AbsoluteAlignment
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.changedToUp
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.positionChange
import androidx.compose.ui.layout.layout
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import com.aliothmoon.maameow.R
import com.aliothmoon.maameow.theme.LocalReduceMotion
import com.aliothmoon.maameow.theme.MaaDesignTokens
import com.aliothmoon.maameow.theme.MaaMotion
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlin.math.hypot
import kotlin.math.roundToInt

internal enum class DockEdge {
    TOP,
    BOTTOM,
    LEFT,
    RIGHT,
    ;

    val isHorizontal: Boolean get() = this == TOP || this == BOTTOM
}

internal data class SafeInsetsPx(
    val left: Float = 0f,
    val top: Float = 0f,
    val right: Float = 0f,
    val bottom: Float = 0f,
)

internal data class ContainerBoundsPx(
    val width: Float,
    val height: Float,
    val cutout: SafeInsetsPx = SafeInsetsPx(),
)

internal data class FloatingDock(
    val edge: DockEdge = DockEdge.TOP,
    /** 沿贴靠边归一化位置 [0, 1] */
    val fraction: Float = 0.5f,
)

internal data class FloatOffset(
    val x: Float,
    val y: Float,
)

private val HandleLongSide = 64.dp
private val HandleShortSide = 28.dp
private val HandleVisualLong = 46.dp
private val HandleVisualShort = 12.dp
private val HandleCornerPad = 24.dp
private val CapsuleButtonSize = 40.dp
private val CapsulePadding = 4.dp
private val CapsuleShortSide = CapsuleButtonSize + CapsulePadding * 2
private val CapsuleEdgeInset = 8.dp
private val CapsuleCornerPad = 12.dp

private const val INTRO_AUTO_COLLAPSE_MS = 2500L
private const val AUTO_COLLAPSE_MS = 3000L
private const val IDLE_DIM_MS = 2500L
private const val IDLE_ALPHA = 0.42f

internal fun resolveDockedTopLeft(
    dock: FloatingDock,
    bounds: ContainerBoundsPx,
    itemWidthPx: Float,
    itemHeightPx: Float,
    edgeInsetPx: Float,
    cornerPadPx: Float,
): FloatOffset {
    val f = dock.fraction.coerceIn(0f, 1f)
    val cutout = bounds.cutout

    return when (dock.edge) {
        DockEdge.TOP, DockEdge.BOTTOM -> {
            val (minX, maxX) = trackRange(bounds.width, itemWidthPx, cutout.left, cutout.right, cornerPadPx)
            val (minY, maxY) = safeAxisRange(bounds.height, itemHeightPx, cutout.top, cutout.bottom)
            val rawY = if (dock.edge == DockEdge.TOP) cutout.top + edgeInsetPx
            else bounds.height - cutout.bottom - edgeInsetPx - itemHeightPx
            FloatOffset(
                x = minX + (maxX - minX) * f,
                y = rawY.coerceIn(minY, maxY),
            )
        }

        DockEdge.LEFT, DockEdge.RIGHT -> {
            val (minY, maxY) = trackRange(bounds.height, itemHeightPx, cutout.top, cutout.bottom, cornerPadPx)
            val (minX, maxX) = safeAxisRange(bounds.width, itemWidthPx, cutout.left, cutout.right)
            val rawX = if (dock.edge == DockEdge.LEFT) cutout.left + edgeInsetPx
            else bounds.width - cutout.right - edgeInsetPx - itemWidthPx
            FloatOffset(
                x = rawX.coerceIn(minX, maxX),
                y = minY + (maxY - minY) * f,
            )
        }
    }
}

internal fun snapToNearestEdge(
    center: FloatOffset,
    bounds: ContainerBoundsPx,
    itemWidthPx: Float,
    itemHeightPx: Float,
    cornerPadPx: Float,
): FloatingDock {
    if (bounds.width <= 0f || bounds.height <= 0f) return FloatingDock()
    val cutout = bounds.cutout
    val halfW = itemWidthPx / 2f
    val halfH = itemHeightPx / 2f

    val dTop = (center.y - halfH - cutout.top).coerceAtLeast(0f)
    val dBottom = (bounds.height - cutout.bottom - (center.y + halfH)).coerceAtLeast(0f)
    val dLeft = (center.x - halfW - cutout.left).coerceAtLeast(0f)
    val dRight = (bounds.width - cutout.right - (center.x + halfW)).coerceAtLeast(0f)

    val edge = listOf(
        DockEdge.TOP to dTop,
        DockEdge.RIGHT to dRight,
        DockEdge.BOTTOM to dBottom,
        DockEdge.LEFT to dLeft,
    ).minBy { it.second }.first

    val trackItemSize = maxOf(itemWidthPx, itemHeightPx)
    val (axisCenter, range) = if (edge.isHorizontal) {
        center.x to trackRange(bounds.width, trackItemSize, cutout.left, cutout.right, cornerPadPx)
    } else {
        center.y to trackRange(bounds.height, trackItemSize, cutout.top, cutout.bottom, cornerPadPx)
    }
    val (minPos, maxPos) = range
    val fraction = if (maxPos <= minPos) 0.5f
    else ((axisCenter - trackItemSize / 2f - minPos) / (maxPos - minPos)).coerceIn(0f, 1f)

    return FloatingDock(edge = edge, fraction = fraction)
}

internal fun clampDragTopLeft(
    x: Float,
    y: Float,
    bounds: ContainerBoundsPx,
    itemWidthPx: Float,
    itemHeightPx: Float,
): FloatOffset {
    val (minX, maxX) = safeAxisRange(bounds.width, itemWidthPx, bounds.cutout.left, bounds.cutout.right)
    val (minY, maxY) = safeAxisRange(bounds.height, itemHeightPx, bounds.cutout.top, bounds.cutout.bottom)
    return FloatOffset(x = x.coerceIn(minX, maxX), y = y.coerceIn(minY, maxY))
}

private fun safeAxisRange(
    total: Float,
    itemSize: Float,
    startInset: Float,
    endInset: Float,
): Pair<Float, Float> {
    val hardMin = startInset.coerceAtMost((total - itemSize).coerceAtLeast(0f))
    val hardMax = (total - endInset - itemSize).coerceAtLeast(hardMin)
    return hardMin to hardMax
}

private fun trackRange(
    total: Float,
    itemSize: Float,
    startInset: Float,
    endInset: Float,
    cornerPad: Float,
): Pair<Float, Float> {
    val (hardMin, hardMax) = safeAxisRange(total, itemSize, startInset, endInset)
    val mid = (hardMin + hardMax) / 2f
    val minPos = (hardMin + cornerPad).coerceAtMost(mid)
    val maxPos = (hardMax - cornerPad).coerceAtLeast(minPos)
    return minPos to maxPos
}

@Composable
internal fun currentCutoutSafeInsetsPx(): SafeInsetsPx {
    val density = LocalDensity.current
    val layoutDirection = LocalLayoutDirection.current
    val cutout = WindowInsets.displayCutout
    return SafeInsetsPx(
        left = cutout.getLeft(density, layoutDirection).toFloat(),
        top = cutout.getTop(density).toFloat(),
        right = cutout.getRight(density, layoutDirection).toFloat(),
        bottom = cutout.getBottom(density).toFloat(),
    )
}

@Stable
private class FloatingDragHandler(
    val onPressChange: (Boolean) -> Unit,
    val onDragStart: () -> Unit,
    val onDragDelta: (Float, Float) -> Unit,
    val onDragEnd: () -> Unit,
)

private class DragCenterHolder(var center: FloatOffset = FloatOffset(0f, 0f))

@Composable
internal fun FullscreenPreviewControls(
    containerSize: IntSize,
    cutout: SafeInsetsPx,
    canInjectInput: Boolean,
    isInputBarVisible: Boolean,
    dock: FloatingDock,
    onDockChange: (FloatingDock) -> Unit,
    onExitFullscreen: () -> Unit,
    onToggleInputBar: () -> Unit,
) {
    if (containerSize.width <= 0 || containerSize.height <= 0) return

    val density = LocalDensity.current
    val reduceMotion = LocalReduceMotion.current
    val scope = rememberCoroutineScope()

    var expanded by remember { mutableStateOf(true) }
    var isIntro by remember { mutableStateOf(true) }
    var isPressed by remember { mutableStateOf(false) }
    var isDragging by remember { mutableStateOf(false) }
    var dimmed by remember { mutableStateOf(false) }
    var interactionNonce by remember { mutableIntStateOf(0) }

    LaunchedEffect(isInputBarVisible) {
        if (isInputBarVisible) {
            expanded = false
            isIntro = false
        }
    }

    LaunchedEffect(expanded, isPressed, isDragging, isInputBarVisible, interactionNonce) {
        if (isInputBarVisible || isPressed || isDragging) {
            dimmed = false
            return@LaunchedEffect
        }
        if (expanded) {
            dimmed = false
            delay(if (isIntro) INTRO_AUTO_COLLAPSE_MS else AUTO_COLLAPSE_MS)
            isIntro = false
            expanded = false
        } else {
            dimmed = false
            delay(IDLE_DIM_MS)
            dimmed = true
        }
    }

    if (isInputBarVisible) return

    val buttonCount = if (canInjectInput) 3 else 2
    val capsuleLongSide = CapsuleButtonSize * buttonCount + CapsulePadding * 2
    val handleWidthDp = if (dock.edge.isHorizontal) HandleLongSide else HandleShortSide
    val handleHeightDp = if (dock.edge.isHorizontal) HandleShortSide else HandleLongSide
    val capsuleWidthDp = if (dock.edge.isHorizontal) capsuleLongSide else CapsuleShortSide
    val capsuleHeightDp = if (dock.edge.isHorizontal) CapsuleShortSide else capsuleLongSide
    val activeWidthDp = if (expanded) capsuleWidthDp else handleWidthDp
    val activeHeightDp = if (expanded) capsuleHeightDp else handleHeightDp

    val bounds = ContainerBoundsPx(
        width = containerSize.width.toFloat(),
        height = containerSize.height.toFloat(),
        cutout = cutout,
    )
    val activeWPx = with(density) { activeWidthDp.toPx() }
    val activeHPx = with(density) { activeHeightDp.toPx() }
    val edgeInsetPx = with(density) { if (expanded) CapsuleEdgeInset.toPx() else 0f }
    val cornerPadPx = with(density) {
        if (expanded) CapsuleCornerPad.toPx() else HandleCornerPad.toPx()
    }

    val targetTopLeft = resolveDockedTopLeft(
        dock = dock,
        bounds = bounds,
        itemWidthPx = activeWPx,
        itemHeightPx = activeHPx,
        edgeInsetPx = edgeInsetPx,
        cornerPadPx = cornerPadPx,
    )
    val targetCenter = FloatOffset(
        x = targetTopLeft.x + activeWPx / 2f,
        y = targetTopLeft.y + activeHPx / 2f,
    )

    val centerX = remember { Animatable(targetCenter.x) }
    val centerY = remember { Animatable(targetCenter.y) }
    var initialized by remember { mutableStateOf(false) }

    LaunchedEffect(targetCenter, isDragging, reduceMotion) {
        if (isDragging) return@LaunchedEffect
        if (!initialized) {
            centerX.snapTo(targetCenter.x)
            centerY.snapTo(targetCenter.y)
            initialized = true
        } else {
            val animSpec = MaaMotion.spec<Float>(reduceMotion, MaaMotion.Medium)
            launch { centerX.animateTo(targetCenter.x, animSpec) }
            launch { centerY.animateTo(targetCenter.y, animSpec) }
        }
    }

    // 同步记录拖拽中心，避开同帧异步 snapTo 读到旧值
    val dragHolder = remember { DragCenterHolder() }
    val latestBounds by rememberUpdatedState(bounds)
    val latestActiveSize by rememberUpdatedState(FloatOffset(activeWPx, activeHPx))
    val latestCornerPad by rememberUpdatedState(cornerPadPx)
    val latestOnDockChange by rememberUpdatedState(onDockChange)

    val dragHandler = remember {
        FloatingDragHandler(
            onPressChange = { pressed ->
                isPressed = pressed
                if (pressed) dimmed = false
            },
            onDragStart = {
                isIntro = false
                isDragging = true
                dimmed = false
                dragHolder.center = FloatOffset(centerX.value, centerY.value)
            },
            onDragDelta = { dx, dy ->
                val itemW = latestActiveSize.x
                val itemH = latestActiveSize.y
                val nextTopLeft = clampDragTopLeft(
                    x = dragHolder.center.x - itemW / 2f + dx,
                    y = dragHolder.center.y - itemH / 2f + dy,
                    bounds = latestBounds,
                    itemWidthPx = itemW,
                    itemHeightPx = itemH,
                )
                val nextCenter = FloatOffset(nextTopLeft.x + itemW / 2f, nextTopLeft.y + itemH / 2f)
                dragHolder.center = nextCenter
                scope.launch {
                    centerX.snapTo(nextCenter.x)
                    centerY.snapTo(nextCenter.y)
                }
            },
            onDragEnd = {
                isDragging = false
                val snapped = snapToNearestEdge(
                    center = dragHolder.center,
                    bounds = latestBounds,
                    itemWidthPx = latestActiveSize.x,
                    itemHeightPx = latestActiveSize.y,
                    cornerPadPx = latestCornerPad,
                )
                interactionNonce++
                latestOnDockChange(snapped)
            },
        )
    }

    val controlAlpha by animateFloatAsState(
        targetValue = if (dimmed && !isDragging && !isPressed) IDLE_ALPHA else 1f,
        animationSpec = MaaMotion.spec(reduceMotion, MaaMotion.Medium, MaaMotion.Linear),
        label = "floating_controls_alpha",
    )

    val gestureExclusion = if (!dock.edge.isHorizontal) {
        Modifier.systemGestureExclusion()
    } else {
        Modifier
    }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .layout { measurable, constraints ->
                val placeable = measurable.measure(constraints.copy(minWidth = 0, minHeight = 0))
                layout(constraints.maxWidth, constraints.maxHeight) {
                    // placement 阶段读动画值免重测，place 避开 RTL 镜像
                    val clamped = clampDragTopLeft(
                        x = centerX.value - placeable.width / 2f,
                        y = centerY.value - placeable.height / 2f,
                        bounds = bounds,
                        itemWidthPx = placeable.width.toFloat(),
                        itemHeightPx = placeable.height.toFloat(),
                    )
                    placeable.place(clamped.x.roundToInt(), clamped.y.roundToInt())
                }
            },
    ) {
        AnimatedContent(
            targetState = expanded,
            modifier = Modifier.graphicsLayer { alpha = controlAlpha },
            contentAlignment = Alignment.Center,
            transitionSpec = {
                if (reduceMotion) {
                    EnterTransition.None togetherWith ExitTransition.None using
                        SizeTransform(clip = false) { _, _ -> snap() }
                } else {
                    val enter = fadeIn(MaaMotion.spec(false, MaaMotion.Fast, MaaMotion.Linear)) +
                        scaleIn(initialScale = 0.88f, animationSpec = MaaMotion.spec(false, MaaMotion.Fast))
                    val exit = fadeOut(MaaMotion.spec(false, MaaMotion.Fast, MaaMotion.Linear)) +
                        scaleOut(targetScale = 0.88f, animationSpec = MaaMotion.spec(false, MaaMotion.Fast))
                    enter togetherWith exit using SizeTransform(clip = false)
                }
            },
            label = "floating_controls_mode",
        ) { isExpanded ->
            if (!isExpanded) {
                CollapsedEdgeHandle(
                    edge = dock.edge,
                    modifier = Modifier
                        .size(width = handleWidthDp, height = handleHeightDp)
                        .then(gestureExclusion),
                    dragHandler = dragHandler,
                    onTap = {
                        isIntro = false
                        expanded = true
                        interactionNonce++
                    },
                )
            } else {
                ExpandedEdgeCapsule(
                    edge = dock.edge,
                    canInjectInput = canInjectInput,
                    modifier = Modifier
                        .size(width = capsuleWidthDp, height = capsuleHeightDp)
                        .then(gestureExclusion),
                    dragHandler = dragHandler,
                    onExitFullscreen = onExitFullscreen,
                    onToggleInputBar = {
                        isIntro = false
                        expanded = false
                        onToggleInputBar()
                    },
                    onCollapse = {
                        isIntro = false
                        expanded = false
                        interactionNonce++
                    },
                )
            }
        }
    }
}

@Composable
private fun CollapsedEdgeHandle(
    edge: DockEdge,
    dragHandler: FloatingDragHandler,
    onTap: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val expandLabel = stringResource(R.string.preview_controls_expand_cd)
    val currentOnTap by rememberUpdatedState(onTap)

    val alignment = when (edge) {
        DockEdge.TOP -> Alignment.TopCenter
        DockEdge.BOTTOM -> Alignment.BottomCenter
        DockEdge.LEFT -> AbsoluteAlignment.CenterLeft
        DockEdge.RIGHT -> AbsoluteAlignment.CenterRight
    }
    val visualPadding = when (edge) {
        DockEdge.TOP -> PaddingValues.Absolute(top = 4.dp)
        DockEdge.BOTTOM -> PaddingValues.Absolute(bottom = 4.dp)
        DockEdge.LEFT -> PaddingValues.Absolute(left = 4.dp)
        DockEdge.RIGHT -> PaddingValues.Absolute(right = 4.dp)
    }

    Box(
        modifier = modifier
            .semantics {
                contentDescription = expandLabel
                role = Role.Button
            }
            .tapOrDrag(dragHandler = dragHandler, onTap = { currentOnTap() }),
        contentAlignment = alignment,
    ) {
        Surface(
            modifier = Modifier
                .padding(visualPadding)
                .then(
                    if (edge.isHorizontal) Modifier.size(width = HandleVisualLong, height = HandleVisualShort)
                    else Modifier.size(width = HandleVisualShort, height = HandleVisualLong)
                ),
            shape = RoundedCornerShape(4.dp),
            color = Color.Black.copy(alpha = 0.65f),
            border = BorderStroke(1.dp, Color.White.copy(alpha = 0.28f)),
            tonalElevation = 4.dp,
        ) {
            Box(contentAlignment = Alignment.Center) {
                Box(
                    modifier = Modifier
                        .then(
                            if (edge.isHorizontal) Modifier.width(20.dp).height(3.dp)
                            else Modifier.width(3.dp).height(20.dp)
                        )
                        .clip(CircleShape)
                        .background(Color.White.copy(alpha = 0.88f)),
                )
            }
        }
    }
}

@Composable
private fun ExpandedEdgeCapsule(
    edge: DockEdge,
    canInjectInput: Boolean,
    dragHandler: FloatingDragHandler,
    onExitFullscreen: () -> Unit,
    onToggleInputBar: () -> Unit,
    onCollapse: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val collapseLabel = stringResource(R.string.preview_controls_collapse_cd)
    val currentOnCollapse by rememberUpdatedState(onCollapse)

    val foldArrowRotation = when (edge) {
        DockEdge.TOP -> 0f
        DockEdge.RIGHT -> 90f
        DockEdge.BOTTOM -> 180f
        DockEdge.LEFT -> -90f
    }

    Surface(
        modifier = modifier
            // 拦截缝隙点击，防穿透到虚拟屏
            .clickable(
                interactionSource = remember { MutableInteractionSource() },
                indication = null,
            ) {},
        shape = RoundedCornerShape(MaaDesignTokens.CornerRadius.card),
        color = Color.Black.copy(alpha = 0.78f),
        border = BorderStroke(1.dp, Color.White.copy(alpha = 0.2f)),
        tonalElevation = 6.dp,
    ) {
        val content: @Composable () -> Unit = {
            IconButton(
                onClick = onExitFullscreen,
                modifier = Modifier.size(CapsuleButtonSize),
            ) {
                Icon(
                    imageVector = Icons.Rounded.CloseFullscreen,
                    contentDescription = stringResource(R.string.task_close_preview_cd),
                    tint = Color.White.copy(alpha = 0.9f),
                    modifier = Modifier.size(21.dp),
                )
            }
            if (canInjectInput) {
                IconButton(
                    onClick = onToggleInputBar,
                    modifier = Modifier.size(CapsuleButtonSize),
                ) {
                    Icon(
                        imageVector = Icons.Default.Keyboard,
                        contentDescription = stringResource(R.string.preview_input_toggle_cd),
                        tint = Color.White.copy(alpha = 0.9f),
                        modifier = Modifier.size(21.dp),
                    )
                }
            }
            Box(
                modifier = Modifier
                    .size(CapsuleButtonSize)
                    .semantics {
                        contentDescription = collapseLabel
                        role = Role.Button
                    }
                    .tapOrDrag(dragHandler = dragHandler, onTap = { currentOnCollapse() }),
                contentAlignment = Alignment.Center,
            ) {
                Icon(
                    imageVector = Icons.Rounded.KeyboardArrowUp,
                    contentDescription = null,
                    tint = Color.White.copy(alpha = 0.75f),
                    modifier = Modifier
                        .size(22.dp)
                        .graphicsLayer { rotationZ = foldArrowRotation },
                )
            }
        }

        if (edge.isHorizontal) {
            Row(
                modifier = Modifier.padding(CapsulePadding),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.Center,
            ) {
                content()
            }
        } else {
            Column(
                modifier = Modifier.padding(CapsulePadding),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.Center,
            ) {
                content()
            }
        }
    }
}

private fun Modifier.tapOrDrag(
    dragHandler: FloatingDragHandler,
    onTap: () -> Unit,
): Modifier = pointerInput(dragHandler) {
    val touchSlop = viewConfiguration.touchSlop
    awaitEachGesture {
        val down = awaitFirstDown(requireUnconsumed = false)
        down.consume()
        dragHandler.onPressChange(true)
        var dragging = false
        var accX = 0f
        var accY = 0f
        try {
            while (true) {
                val event = awaitPointerEvent()
                val change = event.changes.firstOrNull { it.id == down.id } ?: break
                if (!change.pressed) {
                    // 排除 ACTION_CANCEL
                    val normalUp = change.changedToUp()
                    change.consume()
                    if (!dragging && normalUp) {
                        onTap()
                    }
                    break
                }
                val delta = change.positionChange()
                if (!dragging) {
                    accX += delta.x
                    accY += delta.y
                    if (hypot(accX, accY) > touchSlop) {
                        dragging = true
                        dragHandler.onDragStart()
                        dragHandler.onDragDelta(accX, accY)
                    }
                    change.consume()
                } else {
                    if (delta.x != 0f || delta.y != 0f) {
                        dragHandler.onDragDelta(delta.x, delta.y)
                    }
                    change.consume()
                }
            }
        } finally {
            dragHandler.onPressChange(false)
            if (dragging) {
                dragHandler.onDragEnd()
            }
        }
    }
}
