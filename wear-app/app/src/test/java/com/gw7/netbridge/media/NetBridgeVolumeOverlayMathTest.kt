package com.gw7.netbridge.media

import androidx.compose.ui.geometry.Offset
import com.gw7.netbridge.media.NetBridgeVolumeOverlayActivity.Companion.ARC_SWEEP
import com.gw7.netbridge.media.NetBridgeVolumeOverlayActivity.Companion.MAX_VOLUME
import com.gw7.netbridge.media.NetBridgeVolumeOverlayActivity.Companion.arcRadius
import com.gw7.netbridge.media.NetBridgeVolumeOverlayActivity.Companion.arcTravel
import com.gw7.netbridge.media.NetBridgeVolumeOverlayActivity.Companion.clampDragTravel
import com.gw7.netbridge.media.NetBridgeVolumeOverlayActivity.Companion.volumeStep
import kotlin.math.cos
import kotlin.math.sin
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class NetBridgeVolumeOverlayMathTest {
    private fun offsetAtScreenAngle(degrees: Double): Offset {
        val rad = Math.toRadians(degrees)
        return Offset((100f * cos(rad)).toFloat(), (100f * sin(rad)).toFloat())
    }

    @Test
    fun arcTravelAndVolumeStepMap159To381Degrees() {
        // 159 deg (bottom-left start) -> travel 0 -> volume 0
        val startTravel = arcTravel(offsetAtScreenAngle(159.0))
        assertEquals(0f, startTravel, 0.5f)
        assertEquals(0, volumeStep(startTravel))

        // 270 deg (top center) -> travel 111 deg -> volume 8 (half of 16)
        val midTravel = arcTravel(offsetAtScreenAngle(270.0))
        assertEquals(111f, midTravel, 0.5f)
        assertEquals(8, volumeStep(midTravel))

        // 21 deg (= 381 deg, bottom-right end) -> travel 222 deg -> volume 16
        val endTravel = arcTravel(offsetAtScreenAngle(21.0))
        assertEquals(ARC_SWEEP, endTravel, 0.5f)
        assertEquals(MAX_VOLUME, volumeStep(endTravel))
    }

    @Test
    fun gapAroundBottomCenterClampsCleanlyWithoutJumping() {
        // Screen bottom-center = 90 deg -> travel = 291 deg (midway in gap (222..360)).
        val bottomGapTravel = arcTravel(offsetAtScreenAngle(90.0))
        assertEquals(291f, bottomGapTravel, 0.5f)

        // When dragging from near max (upper/right), holds at 222 (16); from low, clamps to 0.
        assertEquals(ARC_SWEEP, clampDragTravel(bottomGapTravel, wasUpperHalf = true), 0.01f)
        assertEquals(0f, clampDragTravel(bottomGapTravel, wasUpperHalf = false), 0.01f)

        // Near bottom-left just before start (e.g. 150 deg -> travel 351 deg) snaps to start (0).
        val nearStartGap = arcTravel(offsetAtScreenAngle(150.0))
        assertEquals(0f, clampDragTravel(nearStartGap, wasUpperHalf = true), 0.01f)
    }

    @Test
    fun arcRadiusMatchesRoundWatch40mmAnd44mmProportions() {
        // Simulated 216dp watch (40mm): 0.306 * 216 = 66.096dp.
        val r40 = arcRadius(216f * 2f, 21f * 2f) / 2f
        assertEquals(66.1f, r40, 0.5f)

        // Simulated 225dp watch (44mm): 0.306 * 225 = 68.85dp.
        val r44 = arcRadius(225f * 2f, 21f * 2f) / 2f
        assertEquals(68.85f, r44, 0.5f)
        assertTrue(r44 * 2f + 21f * 2f <= 225f * 2f)
    }
}
