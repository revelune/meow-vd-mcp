package com.meowvd.studio.overlay

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class AnnotationManagerTest {

    @Before
    fun setUp() {
        AnnotationManager.clear()
    }

    @Test
    fun addSingleAndBatchSupportsAllShapesAndNormalizesFields() {
        val t0 = 1_000L
        val circle = AnnotationManager.addAnnotation(
            id = "c1",
            type = AnnotationType.CIRCLE,
            x = 0.5f,
            y = 0.5f,
            radius = 0.08f,
            text = "Tap here",
            colorHex = "not-a-color",
            strokeWidthPx = 999f,
            ttlMs = 50L,
            nowMs = t0
        )

        assertEquals(AnnotationManager.DEFAULT_COLOR_HEX, circle.colorHex)
        assertEquals(AnnotationManager.MAX_STROKE_WIDTH_PX, circle.strokeWidthPx, 0.001f)
        assertEquals(AnnotationManager.MIN_TTL_MS, circle.ttlMs)
        assertEquals(t0 + AnnotationManager.MIN_TTL_MS, circle.expiresAtMs)

        val batch = listOf(
            AnnotationItem(
                id = "r1",
                type = AnnotationType.RECT,
                x = 0.1f,
                y = 0.2f,
                x2 = 0.4f,
                y2 = 0.6f,
                colorHex = "#00ff88",
                ttlMs = 999_999L,
                createdAtMs = t0
            ),
            AnnotationItem(
                id = "a1",
                type = AnnotationType.ARROW,
                x = 0.2f,
                y = 0.2f,
                x2 = 0.8f,
                y2 = 0.7f,
                strokeWidthPx = -3f,
                ttlMs = 4_000L,
                createdAtMs = t0
            ),
            AnnotationItem(
                id = "t1",
                type = AnnotationType.TEXT,
                x = 0.5f,
                y = 0.1f,
                text = "Hint",
                colorHex = "#aa112233",
                ttlMs = 4_000L,
                createdAtMs = t0
            )
        )
        val stored = AnnotationManager.addBatch(batch, nowMs = t0)
        assertEquals(3, stored.size)
        assertEquals("#00FF88", stored[0].colorHex)
        assertEquals(AnnotationManager.MAX_TTL_MS, stored[0].ttlMs)
        assertEquals(t0 + AnnotationManager.MAX_TTL_MS, stored[0].expiresAtMs)
        assertEquals(AnnotationManager.MIN_STROKE_WIDTH_PX, stored[1].strokeWidthPx, 0.001f)
        assertEquals("#AA112233", stored[2].colorHex)

        val active = AnnotationManager.activeAnnotations(nowMs = t0)
        assertEquals(4, active.size)
        assertEquals(listOf("c1", "r1", "a1", "t1"), active.map { it.id })

        // Replacing an existing id updates in place without creating duplicates.
        AnnotationManager.addAnnotation(
            id = "c1",
            type = AnnotationType.CIRCLE,
            x = 0.25f,
            y = 0.75f,
            ttlMs = 2_000L,
            nowMs = t0 + 10L
        )
        val afterReplace = AnnotationManager.activeAnnotations(nowMs = t0 + 10L)
        assertEquals(4, afterReplace.size)
        val updated = afterReplace.first { it.id == "c1" }
        assertEquals(0.25f, updated.x, 0.0001f)
        assertEquals(2_000L, updated.ttlMs)
    }

    @Test
    fun capsActiveAnnotationsAt64DroppingOldest() {
        val t0 = 10_000L
        val items = (1..80).map { idx ->
            AnnotationItem(
                id = "id-$idx",
                type = AnnotationType.CIRCLE,
                x = 0.5f,
                y = 0.5f,
                ttlMs = 5_000L,
                createdAtMs = t0
            )
        }
        AnnotationManager.addBatch(items, nowMs = t0)

        val active = AnnotationManager.activeAnnotations(nowMs = t0)
        assertEquals(AnnotationManager.MAX_ANNOTATIONS, active.size)
        assertEquals("id-17", active.first().id)
        assertEquals("id-80", active.last().id)
        assertEquals(AnnotationManager.MAX_ANNOTATIONS, AnnotationManager.annotations.value.size)
    }

    @Test
    fun prunesExpiredAnnotationsAndComputesFadeAlpha() {
        val t0 = 5_000L
        val shortItem = AnnotationManager.addAnnotation(
            id = "short",
            type = AnnotationType.TEXT,
            x = 0.5f,
            y = 0.5f,
            text = "Soon gone",
            ttlMs = 500L,
            nowMs = t0
        )
        val longItem = AnnotationManager.addAnnotation(
            id = "long",
            type = AnnotationType.RECT,
            x = 0.1f,
            y = 0.1f,
            x2 = 0.3f,
            y2 = 0.3f,
            ttlMs = 4_000L,
            nowMs = t0
        )

        // Short item (500ms < 600ms fade window) starts at full alpha and fades linearly.
        assertEquals(1f, AnnotationManager.computeAlphaFactor(shortItem, t0), 0.001f)
        assertEquals(0.5f, AnnotationManager.computeAlphaFactor(shortItem, t0 + 250L), 0.001f)
        assertEquals(0f, AnnotationManager.computeAlphaFactor(shortItem, t0 + 500L), 0.001f)

        // Long item stays solid until the last 600ms.
        assertEquals(1f, AnnotationManager.computeAlphaFactor(longItem, t0 + 3_400L), 0.001f)
        assertEquals(0.5f, AnnotationManager.computeAlphaFactor(longItem, t0 + 3_700L), 0.001f)
        assertEquals(0f, AnnotationManager.computeAlphaFactor(longItem, t0 + 4_000L), 0.001f)

        // Pruning at t0 + 500ms drops shortItem and keeps StateFlow in sync.
        val midActive = AnnotationManager.activeAnnotations(nowMs = t0 + 500L)
        assertEquals(listOf("long"), midActive.map { it.id })
        assertEquals(listOf("long"), AnnotationManager.annotations.value.map { it.id })

        // Pruning at t0 + 4000ms empties everything.
        val endActive = AnnotationManager.activeAnnotations(nowMs = t0 + 4_000L)
        assertTrue(endActive.isEmpty())
        assertTrue(AnnotationManager.annotations.value.isEmpty())
    }

    @Test
    fun clearSingleAndClearAllWorkProperly() {
        val t0 = 2_000L
        AnnotationManager.addAnnotation(id = "one", type = AnnotationType.CIRCLE, x = 0.2f, y = 0.2f, nowMs = t0)
        AnnotationManager.addAnnotation(id = "two", type = AnnotationType.ARROW, x = 0.3f, y = 0.3f, x2 = 0.6f, y2 = 0.6f, nowMs = t0)
        AnnotationManager.addAnnotation(id = "three", type = AnnotationType.TEXT, x = 0.5f, y = 0.8f, text = "ok", nowMs = t0)

        assertEquals(0, AnnotationManager.clear("missing"))
        assertEquals(3, AnnotationManager.annotations.value.size)

        assertEquals(1, AnnotationManager.clear("two"))
        assertEquals(listOf("one", "three"), AnnotationManager.annotations.value.map { it.id })

        assertEquals(2, AnnotationManager.clear(null))
        assertTrue(AnnotationManager.annotations.value.isEmpty())
    }

    @Test
    fun resolvePointAndRadiusHandleNormalizedPixelsAndBounds() {
        val (nx, ny) = AnnotationManager.resolvePoint(0.5f, 0.25f, normalized = true, width = 1080, height = 2400)
        assertEquals(540f, nx, 0.001f)
        assertEquals(600f, ny, 0.001f)

        val (cx, cy) = AnnotationManager.resolvePoint(1.5f, -0.3f, normalized = true, width = 1000, height = 2000)
        assertEquals(1000f, cx, 0.001f)
        assertEquals(0f, cy, 0.001f)

        val (fx, fy) = AnnotationManager.resolvePoint(Float.NaN, Float.POSITIVE_INFINITY, normalized = true, width = 1000, height = 2000)
        assertEquals(0f, fx, 0.001f)
        assertEquals(0f, fy, 0.001f)

        val (px, py) = AnnotationManager.resolvePoint(123f, 456f, normalized = false, width = 1080, height = 2400)
        assertEquals(123f, px, 0.001f)
        assertEquals(456f, py, 0.001f)

        val (zx, zy) = AnnotationManager.resolvePoint(0.5f, 0.5f, normalized = true, width = 0, height = 100)
        assertEquals(0f, zx, 0.001f)
        assertEquals(0f, zy, 0.001f)

        assertEquals(100f, AnnotationManager.resolveRadius(0.1f, normalized = true, width = 1000, height = 2000), 0.001f)
        assertEquals(42f, AnnotationManager.resolveRadius(42f, normalized = false, width = 1000, height = 2000), 0.001f)
        assertEquals(0f, AnnotationManager.resolveRadius(-5f, normalized = false, width = 1000, height = 2000), 0.001f)
    }

    @Test
    fun wireTypeAndColorParsingHelpersWorkWithoutAndroid() {
        assertEquals(AnnotationType.CIRCLE, AnnotationType.fromWire("circle"))
        assertEquals(AnnotationType.RECT, AnnotationType.fromWire("  RECT "))
        assertEquals(AnnotationType.ARROW, AnnotationType.fromWire("Arrow"))
        assertEquals(AnnotationType.TEXT, AnnotationType.fromWire("text"))
        assertNull(AnnotationType.fromWire("polygon"))

        assertEquals(0xFFFF4D6D.toInt(), AnnotationManager.parseColorArgb("#FF4D6D"))
        assertEquals(0x8000FF88.toInt(), AnnotationManager.parseColorArgb("#8000ff88"))
        assertEquals(0xFFFF4D6D.toInt(), AnnotationManager.parseColorArgb("invalid"))
    }
}
