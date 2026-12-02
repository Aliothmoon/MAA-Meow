package com.aliothmoon.maameow.presentation.view.background

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class FullscreenPreviewControlsTest {

    @Test
    fun dockedTopLeftRespectsEdgeInsetCutoutAndCornerPad() {
        val bounds = ContainerBoundsPx(
            width = 1000f,
            height = 500f,
            cutout = SafeInsetsPx(left = 40f, top = 20f, right = 60f, bottom = 30f),
        )

        val topCenter = resolveDockedTopLeft(
            dock = FloatingDock(DockEdge.TOP, 0.5f),
            bounds = bounds,
            itemWidthPx = 100f,
            itemHeightPx = 40f,
            edgeInsetPx = 0f,
            cornerPadPx = 50f,
        )
        assertEquals(440f, topCenter.x, 0.01f)
        assertEquals(20f, topCenter.y, 0.01f)

        val rightEnd = resolveDockedTopLeft(
            dock = FloatingDock(DockEdge.RIGHT, 1f),
            bounds = bounds,
            itemWidthPx = 40f,
            itemHeightPx = 100f,
            edgeInsetPx = 10f,
            cornerPadPx = 50f,
        )
        assertEquals(1000f - 60f - 10f - 40f, rightEnd.x, 0.01f)
        assertEquals(500f - 30f - 50f - 100f, rightEnd.y, 0.01f)
    }

    @Test
    fun dockedBottomAndLeftRespectCutoutAndEdgeInset() {
        val bounds = ContainerBoundsPx(
            width = 2400f,
            height = 1080f,
            cutout = SafeInsetsPx(left = 88f, top = 0f, right = 0f, bottom = 24f),
        )

        val bottomLeft = resolveDockedTopLeft(
            dock = FloatingDock(DockEdge.BOTTOM, 0f),
            bounds = bounds,
            itemWidthPx = 180f,
            itemHeightPx = 80f,
            edgeInsetPx = 16f,
            cornerPadPx = 40f,
        )
        assertEquals(88f + 40f, bottomLeft.x, 0.01f)
        assertEquals(1080f - 24f - 16f - 80f, bottomLeft.y, 0.01f)

        val leftMid = resolveDockedTopLeft(
            dock = FloatingDock(DockEdge.LEFT, 0.5f),
            bounds = bounds,
            itemWidthPx = 80f,
            itemHeightPx = 180f,
            edgeInsetPx = 0f,
            cornerPadPx = 40f,
        )
        assertEquals(88f, leftMid.x, 0.01f)
        assertEquals(438f, leftMid.y, 0.01f)
    }

    @Test
    fun tinyContainerStillClampsInsideBounds() {
        val pos = resolveDockedTopLeft(
            dock = FloatingDock(DockEdge.TOP, 0.9f),
            bounds = ContainerBoundsPx(120f, 80f, SafeInsetsPx(left = 10f, right = 10f)),
            itemWidthPx = 100f,
            itemHeightPx = 40f,
            edgeInsetPx = 8f,
            cornerPadPx = 48f,
        )
        assertTrue(pos.x in 0f..20f)
        assertTrue(pos.y in 0f..40f)
    }

    @Test
    fun snapToNearestEdgeUsesOuterBoxGapWithoutOrientationBias() {
        val bounds = ContainerBoundsPx(width = 1920f, height = 1080f)
        val itemW = 256f
        val itemH = 96f
        val snapped = snapToNearestEdge(
            center = FloatOffset(x = 1920f - itemW / 2f, y = 40f + itemH / 2f),
            bounds = bounds,
            itemWidthPx = itemW,
            itemHeightPx = itemH,
            cornerPadPx = 24f,
        )
        assertEquals(DockEdge.RIGHT, snapped.edge)
    }

    @Test
    fun expandedBarDraggedToTrackEndSnapsWithoutBounceBack() {
        val bounds = ContainerBoundsPx(
            width = 1920f,
            height = 1080f,
            cutout = SafeInsetsPx(left = 20f, top = 10f, right = 30f, bottom = 10f),
        )
        val itemW = 256f
        val itemH = 96f
        val cornerPad = 24f
        val edgeInset = 16f
        val farRightX = bounds.width - bounds.cutout.right - cornerPad - itemW

        val snapped = snapToNearestEdge(
            center = FloatOffset(x = farRightX + itemW / 2f, y = bounds.cutout.top + edgeInset + itemH / 2f),
            bounds = bounds,
            itemWidthPx = itemW,
            itemHeightPx = itemH,
            cornerPadPx = cornerPad,
        )
        assertEquals(DockEdge.TOP, snapped.edge)
        assertEquals(1f, snapped.fraction, 0.001f)

        val resolved = resolveDockedTopLeft(
            dock = snapped,
            bounds = bounds,
            itemWidthPx = itemW,
            itemHeightPx = itemH,
            edgeInsetPx = edgeInset,
            cornerPadPx = cornerPad,
        )
        assertEquals(farRightX, resolved.x, 0.01f)
    }

    @Test
    fun snapToNearestEdgePicksClosestSideAndNormalizesFraction() {
        val bounds = ContainerBoundsPx(
            width = 1000f,
            height = 500f,
            cutout = SafeInsetsPx(left = 20f, top = 10f, right = 20f, bottom = 10f),
        )

        val nearBottom = snapToNearestEdge(
            center = FloatOffset(500f, 470f),
            bounds = bounds,
            itemWidthPx = 100f,
            itemHeightPx = 40f,
            cornerPadPx = 40f,
        )
        assertEquals(DockEdge.BOTTOM, nearBottom.edge)
        assertEquals(0.5f, nearBottom.fraction, 0.01f)

        val nearLeftTop = snapToNearestEdge(
            center = FloatOffset(40f, 80f),
            bounds = bounds,
            itemWidthPx = 40f,
            itemHeightPx = 100f,
            cornerPadPx = 40f,
        )
        assertEquals(DockEdge.LEFT, nearLeftTop.edge)
        assertEquals(0f, nearLeftTop.fraction, 0.01f)

        val nearRightMid = snapToNearestEdge(
            center = FloatOffset(960f, 250f),
            bounds = bounds,
            itemWidthPx = 40f,
            itemHeightPx = 100f,
            cornerPadPx = 40f,
        )
        assertEquals(DockEdge.RIGHT, nearRightMid.edge)
        assertEquals(0.5f, nearRightMid.fraction, 0.01f)
    }

    @Test
    fun snapToNearestEdgeReturnsDefaultOnZeroSize() {
        assertEquals(
            FloatingDock(),
            snapToNearestEdge(
                center = FloatOffset(0f, 0f),
                bounds = ContainerBoundsPx(0f, 500f),
                itemWidthPx = 100f,
                itemHeightPx = 40f,
                cornerPadPx = 20f,
            ),
        )
    }

    @Test
    fun clampDragTopLeftStaysWithinCutoutSafeRect() {
        val clamped = clampDragTopLeft(
            x = -20f,
            y = 600f,
            bounds = ContainerBoundsPx(
                width = 1000f,
                height = 500f,
                cutout = SafeInsetsPx(left = 30f, top = 15f, right = 40f, bottom = 25f),
            ),
            itemWidthPx = 100f,
            itemHeightPx = 40f,
        )
        assertEquals(30f, clamped.x, 0.01f)
        assertEquals(500f - 25f - 40f, clamped.y, 0.01f)
    }
}
