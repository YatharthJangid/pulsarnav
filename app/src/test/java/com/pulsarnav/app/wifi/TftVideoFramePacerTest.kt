package com.pulsarnav.app.wifi

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class TftVideoFramePacerTest {

    @Test
    fun `fps preset fromKey maps all supported keys and defaults to FPS_15`() {
        assertEquals(TftMediaFpsPreset.FPS_15, TftMediaFpsPreset.fromKey("15"))
        assertEquals(TftMediaFpsPreset.FPS_20, TftMediaFpsPreset.fromKey("20"))
        assertEquals(TftMediaFpsPreset.FPS_24, TftMediaFpsPreset.fromKey("24"))
        assertEquals(TftMediaFpsPreset.FPS_30, TftMediaFpsPreset.fromKey("30"))
        assertEquals(TftMediaFpsPreset.FPS_24, TftMediaFpsPreset.fromKey("fps_24"))
        assertEquals(TftMediaFpsPreset.FPS_15, TftMediaFpsPreset.fromKey("60"))
        assertEquals(TftMediaFpsPreset.FPS_15, TftMediaFpsPreset.fromKey(null))
        assertEquals(TftMediaFpsPreset.FPS_15, TftMediaFpsPreset.fromKey(""))
    }

    @Test
    fun `29_97fps input with plus-minus 2ms jitter under FPS_15 has zero double-drops`() {
        val pacer = TftVideoFramePacer()
        val jitterPattern = longArrayOf(0L, -2_000L, 2_000L, -1_500L, 1_500L, -2_000L, 2_000L)
        val frameStepUs = 33_367L
        val selectedIndices = ArrayList<Int>()

        for (i in 0 until 60) {
            val jitter = if (i == 0) 0L else jitterPattern[i % jitterPattern.size]
            val ptsUs = i * frameStepUs + jitter
            if (pacer.shouldSelectFrame(ptsUs, TftMediaFpsPreset.FPS_15)) {
                selectedIndices.add(i)
            }
        }

        // Expect steady every-other frame selection (30 out of 60 frames = 15 FPS).
        assertEquals(30, selectedIndices.size)
        for (i in 1 until selectedIndices.size) {
            val gap = selectedIndices[i] - selectedIndices[i - 1]
            assertEquals("unexpected gap at slot $i: $selectedIndices", 2, gap)
        }
    }

    @Test
    fun `24fps input with plus-minus 2ms jitter under FPS_24 keeps all frames`() {
        val pacer = TftVideoFramePacer()
        val jitterPattern = longArrayOf(0L, 2_000L, -2_000L, 1_800L, -1_800L)
        val frameStepUs = 41_667L
        var kept = 0

        for (i in 0 until 48) {
            val jitter = if (i == 0) 0L else jitterPattern[i % jitterPattern.size]
            val ptsUs = i * frameStepUs + jitter
            if (pacer.shouldSelectFrame(ptsUs, TftMediaFpsPreset.FPS_24)) {
                kept++
            }
        }
        assertEquals(48, kept)
    }

    @Test
    fun `30fps input with plus-minus 2ms jitter under FPS_30 keeps all frames`() {
        val pacer = TftVideoFramePacer()
        val jitterPattern = longArrayOf(0L, 2_000L, -2_000L, 1_500L, -1_500L)
        val frameStepUs = 33_333L
        var kept = 0

        for (i in 0 until 60) {
            val jitter = if (i == 0) 0L else jitterPattern[i % jitterPattern.size]
            val ptsUs = i * frameStepUs + jitter
            if (pacer.shouldSelectFrame(ptsUs, TftMediaFpsPreset.FPS_30)) {
                kept++
            }
        }
        assertEquals(60, kept)
    }

    @Test
    fun `late drop threshold and quality regulator respect per-FPS bounds`() {
        assertEquals(66_667L, TftVideoFramePacer.lateDropThresholdUs(TftMediaFpsPreset.FPS_15))
        assertEquals(50_000L, TftVideoFramePacer.lateDropThresholdUs(TftMediaFpsPreset.FPS_20))
        assertEquals(41_667L, TftVideoFramePacer.lateDropThresholdUs(TftMediaFpsPreset.FPS_24))
        assertEquals(33_333L, TftVideoFramePacer.lateDropThresholdUs(TftMediaFpsPreset.FPS_30))

        // Over target -> step -3 (clamped at 25).
        assertEquals(57, TftVideoFramePacer.adjustQualityForTargetBytes(60, 16_000, 15_000))
        assertEquals(25, TftVideoFramePacer.adjustQualityForTargetBytes(26, 20_000, 15_000))

        // Below 80% of target -> step +2 (clamped at 88).
        assertEquals(62, TftVideoFramePacer.adjustQualityForTargetBytes(60, 11_000, 15_000))
        assertEquals(88, TftVideoFramePacer.adjustQualityForTargetBytes(87, 8_000, 15_000))

        // Inside deadband [80%, 100%] -> hold steady.
        assertEquals(60, TftVideoFramePacer.adjustQualityForTargetBytes(60, 13_500, 15_000))
        assertTrue(TftMediaFpsPreset.FPS_30.targetJpegBytes < TftWifiProtocol.UDP_MAX_JPEG_BYTES)
    }
}
