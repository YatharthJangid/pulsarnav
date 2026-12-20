package com.pulsarnav.app.wifi

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs

class TftMediaFrameComposerTest {

    @Test
    fun `viewport presets match NS400Z shroud geometry`() {
        assertEquals(IntRect(34, 66, 448, 320), TftMediaViewportPreset.LEFT_COCKPIT.rect)
        assertEquals(414, TftMediaViewportPreset.LEFT_COCKPIT.rect.width)
        assertEquals(254, TftMediaViewportPreset.LEFT_COCKPIT.rect.height)

        assertEquals(IntRect(34, 66, 784, 274), TftMediaViewportPreset.TOP_PANORAMA.rect)
        assertEquals(750, TftMediaViewportPreset.TOP_PANORAMA.rect.width)
        assertEquals(208, TftMediaViewportPreset.TOP_PANORAMA.rect.height)

        assertEquals(IntRect(0, 0, 800, 480), TftMediaViewportPreset.FULL_CANVAS.rect)
    }

    @Test
    fun `preset and scale mode fromKey fall back to defaults`() {
        assertEquals(TftMediaViewportPreset.LEFT_COCKPIT, TftMediaViewportPreset.fromKey("unknown"))
        assertEquals(TftMediaViewportPreset.LEFT_COCKPIT, TftMediaViewportPreset.fromKey(null))
        assertEquals(TftMediaViewportPreset.TOP_PANORAMA, TftMediaViewportPreset.fromKey("top_panorama"))
        assertEquals(TftMediaViewportPreset.FULL_CANVAS, TftMediaViewportPreset.fromKey("FULL_CANVAS"))

        assertEquals(TftMediaScaleMode.CENTER_CROP, TftMediaScaleMode.fromKey("unknown"))
        assertEquals(TftMediaScaleMode.FIT_LETTERBOX, TftMediaScaleMode.fromKey("fit_letterbox"))
    }

    @Test
    fun `center crop uses symmetric 50 percent bias for portrait inputs across all presets`() {
        // 1080x1920 -> LEFT_COCKPIT (414x254)
        val left = TftMediaFrameComposer.computePlacement(
            1080, 1920, TftMediaViewportPreset.LEFT_COCKPIT.rect, TftMediaScaleMode.CENTER_CROP
        )
        assertEquals(IntRect(0, 628, 1080, 1291), left.srcRect)
        assertEquals(TftMediaViewportPreset.LEFT_COCKPIT.rect, left.dstRect)
        assertSymmetric(left.srcRect, 1080, 1920)

        // 1080x1920 -> TOP_PANORAMA (750x208)
        val top = TftMediaFrameComposer.computePlacement(
            1080, 1920, TftMediaViewportPreset.TOP_PANORAMA.rect, TftMediaScaleMode.CENTER_CROP
        )
        assertEquals(IntRect(0, 810, 1080, 1110), top.srcRect)
        assertEquals(TftMediaViewportPreset.TOP_PANORAMA.rect, top.dstRect)
        assertSymmetric(top.srcRect, 1080, 1920)

        // 1080x1920 -> FULL_CANVAS (800x480)
        val full = TftMediaFrameComposer.computePlacement(
            1080, 1920, TftMediaViewportPreset.FULL_CANVAS.rect, TftMediaScaleMode.CENTER_CROP
        )
        assertEquals(IntRect(0, 636, 1080, 1284), full.srcRect)
        assertEquals(TftMediaViewportPreset.FULL_CANVAS.rect, full.dstRect)
        assertSymmetric(full.srcRect, 1080, 1920)
    }

    @Test
    fun `center crop uses symmetric 50 percent bias for landscape inputs across all presets`() {
        // 1920x1080 -> LEFT_COCKPIT (414x254, slightly narrower than 16:9 -> trim sides)
        val left = TftMediaFrameComposer.computePlacement(
            1920, 1080, TftMediaViewportPreset.LEFT_COCKPIT.rect, TftMediaScaleMode.CENTER_CROP
        )
        assertEquals(IntRect(80, 0, 1840, 1080), left.srcRect)
        assertEquals(TftMediaViewportPreset.LEFT_COCKPIT.rect, left.dstRect)
        assertSymmetric(left.srcRect, 1920, 1080)

        // 1920x1080 -> TOP_PANORAMA (750x208, much wider than 16:9 -> trim top/bottom)
        val top = TftMediaFrameComposer.computePlacement(
            1920, 1080, TftMediaViewportPreset.TOP_PANORAMA.rect, TftMediaScaleMode.CENTER_CROP
        )
        assertEquals(IntRect(0, 274, 1920, 806), top.srcRect)
        assertEquals(TftMediaViewportPreset.TOP_PANORAMA.rect, top.dstRect)
        assertSymmetric(top.srcRect, 1920, 1080)

        // 1920x1080 -> FULL_CANVAS (800x480 = 5:3, narrower than 16:9 -> trim sides)
        val full = TftMediaFrameComposer.computePlacement(
            1920, 1080, TftMediaViewportPreset.FULL_CANVAS.rect, TftMediaScaleMode.CENTER_CROP
        )
        assertEquals(IntRect(60, 0, 1860, 1080), full.srcRect)
        assertEquals(TftMediaViewportPreset.FULL_CANVAS.rect, full.dstRect)
        assertSymmetric(full.srcRect, 1920, 1080)
    }

    @Test
    fun `center crop uses symmetric 50 percent bias for square inputs across all presets`() {
        val left = TftMediaFrameComposer.computePlacement(
            1000, 1000, TftMediaViewportPreset.LEFT_COCKPIT.rect, TftMediaScaleMode.CENTER_CROP
        )
        assertEquals(IntRect(0, 193, 1000, 807), left.srcRect)
        assertSymmetric(left.srcRect, 1000, 1000)

        val top = TftMediaFrameComposer.computePlacement(
            1000, 1000, TftMediaViewportPreset.TOP_PANORAMA.rect, TftMediaScaleMode.CENTER_CROP
        )
        assertEquals(IntRect(0, 361, 1000, 638), top.srcRect)
        assertSymmetric(top.srcRect, 1000, 1000)

        val full = TftMediaFrameComposer.computePlacement(
            1000, 1000, TftMediaViewportPreset.FULL_CANVAS.rect, TftMediaScaleMode.CENTER_CROP
        )
        assertEquals(IntRect(0, 200, 1000, 800), full.srcRect)
        assertSymmetric(full.srcRect, 1000, 1000)
    }

    @Test
    fun `fit letterbox preserves aspect ratio and stays inside every viewport`() {
        val sources = listOf(1080 to 1920, 1920 to 1080, 1000 to 1000)
        for (preset in TftMediaViewportPreset.values()) {
            val vp = preset.rect
            for ((srcW, srcH) in sources) {
                val p = TftMediaFrameComposer.computePlacement(srcW, srcH, vp, TftMediaScaleMode.FIT_LETTERBOX)
                assertEquals(IntRect(0, 0, srcW, srcH), p.srcRect)
                assertTrue("left out of bounds", p.dstRect.left >= vp.left)
                assertTrue("top out of bounds", p.dstRect.top >= vp.top)
                assertTrue("right out of bounds", p.dstRect.right <= vp.right)
                assertTrue("bottom out of bounds", p.dstRect.bottom <= vp.bottom)

                val srcAspect = srcW.toFloat() / srcH.toFloat()
                val dstAspect = p.dstRect.width.toFloat() / p.dstRect.height.toFloat()
                assertTrue(
                    "aspect mismatch for ${srcW}x$srcH in $preset: src=$srcAspect dst=$dstAspect",
                    abs(srcAspect - dstAspect) < 0.02f
                )

                val leftMargin = p.dstRect.left - vp.left
                val rightMargin = vp.right - p.dstRect.right
                val topMargin = p.dstRect.top - vp.top
                val bottomMargin = vp.bottom - p.dstRect.bottom
                assertTrue("horizontal margins not centered", abs(leftMargin - rightMargin) <= 1)
                assertTrue("vertical margins not centered", abs(topMargin - bottomMargin) <= 1)
            }
        }
    }

    @Test
    fun `pending jpeg frame copy isolates pooled encoder mutations and chunks under 30kb`() {
        val poolBuffer = ByteArray(32_768) { (it * 7 and 0xFF).toByte() }
        val payloadLen = 21_500
        val expectedCopy = poolBuffer.copyOf(payloadLen)

        val pending = PendingJpegFrame.copyFrom(poolBuffer, payloadLen)

        // Simulate next frame immediately overwriting the producer's pooled buffer.
        poolBuffer.fill(0x5A)

        assertEquals(payloadLen, pending.validLength)
        assertArrayEquals(expectedCopy, pending.data)

        val cipher = TftUdpFrameEncoder.createEncryptCipher()
        val chunks = TftUdpFrameEncoder.encodeJpegFrameChunks(pending.data, cipher, pending.validLength)
        assertTrue(chunks.isNotEmpty())
        assertTrue(chunks.all { it.size <= 1024 })

        val oversized = PendingJpegFrame.copyFrom(ByteArray(TftWifiProtocol.UDP_MAX_JPEG_BYTES))
        assertTrue(TftUdpFrameEncoder.encodeJpegFrameChunks(oversized.data, cipher, oversized.validLength).isEmpty())
    }

    private fun assertSymmetric(src: IntRect, totalW: Int, totalH: Int) {
        val leftTrim = src.left
        val rightTrim = totalW - src.right
        val topTrim = src.top
        val bottomTrim = totalH - src.bottom
        assertTrue("horizontal crop asymmetric: left=$leftTrim right=$rightTrim", abs(leftTrim - rightTrim) <= 1)
        assertTrue("vertical crop asymmetric: top=$topTrim bottom=$bottomTrim", abs(topTrim - bottomTrim) <= 1)
    }
}
