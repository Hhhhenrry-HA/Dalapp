package com.henry.dalapp.ui.components

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.unit.IntSize
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class FullScreenImageMathTest {
    @Test fun malformedOrOversizedSourcesAreRejectedBeforeAllocation() {
        for ((width, height) in listOf(0 to 2, 1 to -1, 10000 to 10000, Int.MAX_VALUE to Int.MAX_VALUE, 32769 to 1)) {
            org.junit.Assert.assertNull(imageSample(width, height, 768))
        }
        for (target in listOf(768, 2048)) {
            val sample = requireNotNull(imageSample(4097, 4000, target))
            assertTrue((4097 + sample - 1) / sample <= target)
        }
    }

    @Test fun wideScreenshotCannotBeDraggedVerticallyOffScreen() {
        val container = IntSize(1080, 2400)
        val (fitW, fitH) = fitImageSize(container, imageWidth = 2400, imageHeight = 400)
        assertEquals(1080f, fitW, 0.01f)
        assertEquals(180f, fitH, 0.01f)

        val clamped = clampImageOffset(
            offset = Offset(2000f, 900f),
            scale = 2.5f,
            container = container,
            imageWidth = 2400,
            imageHeight = 400,
        )
        // fittedH * 2.5 = 450 < 2400, so vertical pan must stay locked at 0.
        assertEquals(0f, clamped.y, 0.01f)
        // fittedW * 2.5 = 2700, so max horizontal pan is (2700 - 1080) / 2 = 810.
        assertEquals(810f, clamped.x, 0.01f)
    }

    @Test fun doubleTapAndPinchZoomAnchorAroundFocusPoint() {
        val container = IntSize(1000, 1000)
        val focus = Offset(700f, 600f)
        val nextOffset = zoomAroundPoint(
            currentOffset = Offset.Zero,
            currentScale = 1f,
            nextScale = 2.5f,
            focus = focus,
            pan = Offset.Zero,
            container = container,
            imageWidth = 1000,
            imageHeight = 1000,
        )
        // Screen position of content point q = focus - center after zoom: center + q * 2.5 + nextOffset == focus
        val screenX = 500f + (focus.x - 500f) * 2.5f + nextOffset.x
        val screenY = 500f + (focus.y - 500f) * 2.5f + nextOffset.y
        assertEquals(focus.x, screenX, 0.01f)
        assertEquals(focus.y, screenY, 0.01f)

        val reset = zoomAroundPoint(
            currentOffset = nextOffset,
            currentScale = 2.5f,
            nextScale = 1f,
            focus = focus,
            pan = Offset(50f, 50f),
            container = container,
            imageWidth = 1000,
            imageHeight = 1000,
        )
        assertEquals(Offset.Zero, reset)
        assertTrue(isGifMedia("anim.GIF", "application/octet-stream"))
        assertTrue(isGifMedia("photo", "image/gif"))
    }

    @Test fun slowIncrementalPinchAccumulatesWithoutSnappingBackToOne() {
        val container = IntSize(1000, 1000)
        val focus = Offset(600f, 550f)
        var scale = 1f
        var offset = Offset.Zero
        repeat(20) {
            val (nextScale, nextOffset) = stepImageTransform(
                currentScale = scale,
                currentOffset = offset,
                zoom = 1.008f,
                pan = Offset.Zero,
                focus = focus,
                container = container,
                imageWidth = 1000,
                imageHeight = 1000,
            )
            scale = nextScale
            offset = nextOffset
        }
        assertTrue("Expected accumulated scale > 1.15, got $scale", scale > 1.15f)
        val (keptScale, keptOffset) = settleImageTransform(scale, offset)
        assertEquals(scale, keptScale, 0.0001f)
        assertEquals(offset, keptOffset)

        val (settledScale, settledOffset) = settleImageTransform(1.015f, Offset(12f, -8f))
        assertEquals(1f, settledScale, 0.0001f)
        assertEquals(Offset.Zero, settledOffset)
    }
}
