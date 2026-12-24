package com.gw7.netbridge.health.measure

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class MeasurementGuidanceTest {
    private val keys = listOf("heartRate", "ecg", "spo2", "bia", "mfbia", "skinTemp",
        "hrv", "stress", "breathing", "sweatLoss", "steps", "sync", "profile", "settings")

    private class RecordingPen : MeasureGlyphSink {
        val xs = mutableListOf<Float>()
        val ys = mutableListOf<Float>()
        val strokes = mutableListOf<Float>()
        val cutouts = mutableListOf<Boolean>()
        override fun move(x: Float, y: Float) { xs += x; ys += y }
        override fun line(x: Float, y: Float) = move(x, y)
        override fun cubic(x1: Float, y1: Float, x2: Float, y2: Float, x: Float, y: Float) {
            move(x1, y1); move(x2, y2); move(x, y)
        }
        override fun close() {}
        override fun paint(strokePx: Float, cutout: Boolean) { strokes += strokePx; cutouts += cutout }
    }

    private fun trace(key: String, left: Float, top: Float, box: Float) =
        RecordingPen().also { traceMeasureGlyph(key, left, top, box, it) }

    @Test fun allNamedGlyphsAreDistinctAndFitTheUnitSquare() {
        val signatures = mutableSetOf<Pair<List<Float>, List<Float>>>()
        val fallback = trace("unknown", 0f, 0f, 1f)
        for (key in keys) {
            val p = trace(key, 0f, 0f, 1f)
            assertTrue("$key has drawable ink", p.strokes.isNotEmpty())
            assertFalse("$key fell through to fallback", p.xs == fallback.xs && p.ys == fallback.ys)
            assertTrue("$key glyph duplicated", signatures.add(p.xs to p.ys))
            assertTrue("$key normalized coordinates", (p.xs + p.ys).all { it in 0f..1f })
            assertTrue("$key normalized stroke", p.strokes.all { it in 0f..0.15f })
        }
    }

    @Test fun pathsAndStrokesScaleInBothAxesAtEveryBadgeSize() {
        // Inspect the actual pixel operations supplied to the renderer, including Bezier controls.
        for (key in keys) {
            val unit = trace(key, 0f, 0f, 1f)
            for (box in listOf(19.6f, 30.8f, 64f)) {
                val left = 7f
                val top = 13f
                val px = trace(key, left, top, box)
                assertEquals(unit.xs.size, px.xs.size)
                assertEquals(unit.cutouts, px.cutouts)
                unit.xs.indices.forEach {
                    assertEquals("$key x", left + unit.xs[it] * box, px.xs[it], 0.0001f)
                    assertEquals("$key y", top + unit.ys[it] * box, px.ys[it], 0.0001f)
                }
                unit.strokes.indices.forEach {
                    assertEquals("$key stroke", unit.strokes[it] * box, px.strokes[it], 0.0001f)
                }
                assertTrue("$key too narrow", px.xs.max() - px.xs.min() >= 0.45f * box)
                assertTrue("$key too short", px.ys.max() - px.ys.min() >= 0.45f * box)
                assertEquals("$key off-center x", left + box / 2f, (px.xs.min() + px.xs.max()) / 2f, box * 0.12f)
                assertEquals("$key off-center y", top + box / 2f, (px.ys.min() + px.ys.max()) / 2f, box * 0.12f)
            }
        }
    }
}
