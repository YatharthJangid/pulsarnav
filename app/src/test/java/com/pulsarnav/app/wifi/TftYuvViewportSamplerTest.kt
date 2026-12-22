package com.pulsarnav.app.wifi

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.ByteBuffer
import kotlin.math.abs

class TftYuvViewportSamplerTest {

    @Test
    fun `rotation normalization and display dimensions handle all quadrants`() {
        assertEquals(0, TftYuvViewportSampler.normalizeRotationDegrees(0))
        assertEquals(90, TftYuvViewportSampler.normalizeRotationDegrees(90))
        assertEquals(180, TftYuvViewportSampler.normalizeRotationDegrees(180))
        assertEquals(270, TftYuvViewportSampler.normalizeRotationDegrees(270))
        assertEquals(270, TftYuvViewportSampler.normalizeRotationDegrees(-90))
        assertEquals(0, TftYuvViewportSampler.normalizeRotationDegrees(360))

        assertEquals(IntSize(4, 2), TftYuvViewportSampler.displayDimensions(4, 2, 0))
        assertEquals(IntSize(2, 4), TftYuvViewportSampler.displayDimensions(4, 2, 90))
        assertEquals(IntSize(4, 2), TftYuvViewportSampler.displayDimensions(4, 2, 180))
        assertEquals(IntSize(2, 4), TftYuvViewportSampler.displayDimensions(4, 2, 270))
    }

    @Test
    fun `inverse coordinate mapping respects rotation and non-zero cropRect offset`() {
        // Raw valid crop: x in [8..11] (width=4), y in [4..5] (height=2) inside a padded hardware buffer.
        val crop = IntRect(left = 8, top = 4, right = 12, bottom = 6)

        // 0°: identity offset by cropRect origin.
        assertEquals(8 to 4, TftYuvViewportSampler.mapDisplayToRawPixel(0, 0, crop, 0))
        assertEquals(11 to 5, TftYuvViewportSampler.mapDisplayToRawPixel(3, 1, crop, 0))

        // 90° CW: display is 2x4 -> (0,0) maps to raw bottom-left (8,5); (1,0) maps to raw top-left (8,4).
        assertEquals(8 to 5, TftYuvViewportSampler.mapDisplayToRawPixel(0, 0, crop, 90))
        assertEquals(8 to 4, TftYuvViewportSampler.mapDisplayToRawPixel(1, 0, crop, 90))
        assertEquals(11 to 5, TftYuvViewportSampler.mapDisplayToRawPixel(0, 3, crop, 90))
        assertEquals(11 to 4, TftYuvViewportSampler.mapDisplayToRawPixel(1, 3, crop, 90))

        // 180°: display is 4x2 -> corners flipped across both axes.
        assertEquals(11 to 5, TftYuvViewportSampler.mapDisplayToRawPixel(0, 0, crop, 180))
        assertEquals(8 to 4, TftYuvViewportSampler.mapDisplayToRawPixel(3, 1, crop, 180))

        // 270° CW (90° CCW): display is 2x4 -> (0,0) maps to raw top-right (11,4); (0,3) maps to raw top-left (8,4).
        assertEquals(11 to 4, TftYuvViewportSampler.mapDisplayToRawPixel(0, 0, crop, 270))
        assertEquals(11 to 5, TftYuvViewportSampler.mapDisplayToRawPixel(1, 0, crop, 270))
        assertEquals(8 to 4, TftYuvViewportSampler.mapDisplayToRawPixel(0, 3, crop, 270))
        assertEquals(8 to 5, TftYuvViewportSampler.mapDisplayToRawPixel(1, 3, crop, 270))
    }

    @Test
    fun `yuvToArgb converts canonical BT601 limited-range colors accurately`() {
        assertRgbNear(0, 0, 0, TftYuvViewportSampler.yuvToArgb(16, 128, 128))
        assertRgbNear(255, 255, 255, TftYuvViewportSampler.yuvToArgb(235, 128, 128))
        assertRgbNear(255, 0, 0, TftYuvViewportSampler.yuvToArgb(81, 90, 240))
        assertRgbNear(0, 255, 0, TftYuvViewportSampler.yuvToArgb(145, 54, 34))
        assertRgbNear(0, 0, 255, TftYuvViewportSampler.yuvToArgb(41, 240, 110))
    }

    @Test
    fun `sampleIntoPixels reads semi-planar NV12 with rowStride padding and ignores outside cropRect`() {
        // Frame buffer is 12x6 with rowStride=16 and green sentinel padding outside cropRect (2,0,10,4).
        // Inside cropRect (width=8, height=4), 4 vertical 2x4 blocks: Black, White, Red, Blue.
        val bufW = 12
        val bufH = 6
        val yRowStride = 16
        val uvRowStride = 16 // NV12 interleaved U,V pairs with pixelStride=2

        val yBytes = ByteArray(yRowStride * bufH) { 145.toByte() } // green padding outside crop
        val uvBytes = ByteArray(uvRowStride * (bufH / 2))
        // Fill chroma with green sentinel initially.
        for (row in 0 until bufH / 2) {
            for (col in 0 until bufW / 2) {
                val base = row * uvRowStride + col * 2
                uvBytes[base] = 54.toByte()
                uvBytes[base + 1] = 34.toByte()
            }
        }

        val blocks = listOf(
            Triple(16, 128, 128),  // Black (crop x 0..1 -> raw x 2..3)
            Triple(235, 128, 128), // White (crop x 2..3 -> raw x 4..5)
            Triple(81, 90, 240),   // Red   (crop x 4..5 -> raw x 6..7)
            Triple(41, 240, 110)   // Blue  (crop x 6..7 -> raw x 8..9)
        )
        for ((idx, yuv) in blocks.withIndex()) {
            val (yV, uV, vV) = yuv
            val rawXStart = 2 + idx * 2
            for (ry in 0 until 4) {
                yBytes[ry * yRowStride + rawXStart] = yV.toByte()
                yBytes[ry * yRowStride + rawXStart + 1] = yV.toByte()
            }
            val uvCol = rawXStart / 2
            for (uvRow in 0 until 2) {
                val uvIdx = uvRow * uvRowStride + uvCol * 2
                uvBytes[uvIdx] = uV.toByte()
                uvBytes[uvIdx + 1] = vV.toByte()
            }
        }

        val uBuf = ByteBuffer.wrap(uvBytes)
        val vBuf = ByteBuffer.wrap(uvBytes).apply { position(1) }.slice()

        val planes = YuvFramePlanes(
            y = YuvPlaneData(ByteBuffer.wrap(yBytes), rowStride = yRowStride, pixelStride = 1),
            u = YuvPlaneData(uBuf, rowStride = uvRowStride, pixelStride = 2),
            v = YuvPlaneData(vBuf, rowStride = uvRowStride, pixelStride = 2),
            width = bufW,
            height = bufH,
            cropRect = IntRect(left = 2, top = 0, right = 10, bottom = 4)
        )

        val canvasW = 16
        val canvasH = 8
        val viewport = IntRect(left = 4, top = 2, right = 12, bottom = 6) // exact 8x4 match
        val out = IntArray(canvasW * canvasH) { 0xFF123456.toInt() }

        val placement = TftYuvViewportSampler.sampleIntoPixels(
            planes = planes,
            rotationDegrees = 0,
            viewport = viewport,
            scaleMode = TftMediaScaleMode.CENTER_CROP,
            outPixels = out,
            canvasW = canvasW,
            canvasH = canvasH
        )
        assertEquals(viewport, placement.dstRect)

        // Pixels outside viewport must be solid #000000 (not sentinel 0xFF123456).
        assertEquals(TftYuvViewportSampler.BLACK_ARGB, out[0])
        assertEquals(TftYuvViewportSampler.BLACK_ARGB, out[(canvasH - 1) * canvasW + (canvasW - 1)])

        // Verify all 4 color stripes inside viewport (and zero green padding leakage).
        assertRgbNear(0, 0, 0, out[2 * canvasW + 4])
        assertRgbNear(255, 255, 255, out[2 * canvasW + 6])
        assertRgbNear(255, 0, 0, out[2 * canvasW + 8])
        assertRgbNear(0, 0, 255, out[2 * canvasW + 10])
    }

    @Test
    fun `sampleIntoPixels handles empty buffers safely without throwing`() {
        val empty = ByteBuffer.allocate(0)
        val planes = YuvFramePlanes(
            y = YuvPlaneData(empty, rowStride = 8, pixelStride = 1),
            u = YuvPlaneData(empty, rowStride = 4, pixelStride = 1),
            v = YuvPlaneData(empty, rowStride = 4, pixelStride = 1),
            width = 8,
            height = 4,
            cropRect = IntRect(0, 0, 8, 4)
        )
        val out = IntArray(16 * 8) { 0xFF123456.toInt() }
        TftYuvViewportSampler.sampleIntoPixels(
            planes = planes,
            rotationDegrees = 0,
            viewport = IntRect(0, 0, 8, 4),
            scaleMode = TftMediaScaleMode.CENTER_CROP,
            outPixels = out,
            canvasW = 16,
            canvasH = 8
        )
        assertEquals(TftYuvViewportSampler.BLACK_ARGB, out[0])
        assertEquals(TftYuvViewportSampler.BLACK_ARGB, out[out.lastIndex])

        // Also guard buffers where position == limit (remaining == 0).
        val exhausted = ByteBuffer.allocate(4).apply { position(4) }
        val planesExhausted = planes.copy(
            y = YuvPlaneData(exhausted, rowStride = 4, pixelStride = 1)
        )
        TftYuvViewportSampler.sampleIntoPixels(
            planes = planesExhausted,
            rotationDegrees = 0,
            viewport = IntRect(0, 0, 8, 4),
            scaleMode = TftMediaScaleMode.CENTER_CROP,
            outPixels = out,
            canvasW = 16,
            canvasH = 8
        )
        assertEquals(TftYuvViewportSampler.BLACK_ARGB, out[0])
    }

    @Test
    fun `sampleIntoPixels respects non-zero ByteBuffer position offset`() {
        // Put 3 garbage bytes before the real plane data; set position=3 without calling slice().
        val yArr = byteArrayOf(0, 0, 0, 81.toByte(), 81.toByte(), 81.toByte(), 81.toByte())
        val uArr = byteArrayOf(0, 0, 90.toByte())
        val vArr = byteArrayOf(0, 0, 0, 0, 240.toByte())

        val yBuf = ByteBuffer.wrap(yArr).apply { position(3) }
        val uBuf = ByteBuffer.wrap(uArr).apply { position(2) }
        val vBuf = ByteBuffer.wrap(vArr).apply { position(4) }

        val planes = YuvFramePlanes(
            y = YuvPlaneData(yBuf, rowStride = 2, pixelStride = 1),
            u = YuvPlaneData(uBuf, rowStride = 1, pixelStride = 1),
            v = YuvPlaneData(vBuf, rowStride = 1, pixelStride = 1),
            width = 2,
            height = 2,
            cropRect = IntRect(0, 0, 2, 2)
        )
        val out = IntArray(4 * 4)
        TftYuvViewportSampler.sampleIntoPixels(
            planes = planes,
            rotationDegrees = 0,
            viewport = IntRect(0, 0, 2, 2),
            scaleMode = TftMediaScaleMode.CENTER_CROP,
            outPixels = out,
            canvasW = 4,
            canvasH = 4
        )
        // Expected BT.601 red (Y=81, U=90, V=240), not garbage 0s before position().
        assertRgbNear(255, 0, 0, out[0])
        assertEquals(TftYuvViewportSampler.BLACK_ARGB, out[3])
    }

    @Test
    fun `reused YuvScratchBuffers matches fresh call across all rotations and sizes`() {
        val scratch = YuvScratchBuffers()
        val canvasW = 24
        val canvasH = 16
        val reusedOut = IntArray(canvasW * canvasH)
        val cases = listOf(
            Triple(6, 4, IntRect(1, 0, 5, 4)),   // padded cropRect
            Triple(8, 6, IntRect(0, 0, 8, 6)),   // larger frame
            Triple(4, 4, IntRect(0, 0, 4, 4))    // smaller square frame
        )
        val viewports = listOf(
            IntRect(2, 2, 18, 12),
            IntRect(4, 1, 20, 15),
            IntRect(0, 0, 24, 16)
        )
        val rotations = listOf(0, 90, 180, 270)

        for ((caseIdx, spec) in cases.withIndex()) {
            val (w, h, crop) = spec
            val yRowStride = w + 4
            val uvRowStride = ((w + 1) / 2) * 2 + 2
            val yArr = ByteArray(yRowStride * h) { idx -> (24 + ((idx * 13 + caseIdx * 7) % 190)).toByte() }
            val uArr = ByteArray(uvRowStride * ((h + 1) / 2)) { idx -> (40 + ((idx * 17 + caseIdx * 11) % 180)).toByte() }
            val vArr = ByteArray(uvRowStride * ((h + 1) / 2)) { idx -> (50 + ((idx * 19 + caseIdx * 5) % 170)).toByte() }

            val planes = YuvFramePlanes(
                y = YuvPlaneData(ByteBuffer.wrap(yArr), rowStride = yRowStride, pixelStride = 1),
                u = YuvPlaneData(ByteBuffer.wrap(uArr), rowStride = uvRowStride, pixelStride = 2),
                v = YuvPlaneData(ByteBuffer.wrap(vArr).apply { position(1) }.slice(), rowStride = uvRowStride, pixelStride = 2),
                width = w,
                height = h,
                cropRect = crop
            )

            for (rot in rotations) {
                val vp = viewports[caseIdx]
                val freshOut = IntArray(canvasW * canvasH) { 0xFF0A0B0C.toInt() }
                val freshPlacement = TftYuvViewportSampler.sampleIntoPixels(
                    planes = planes,
                    rotationDegrees = rot,
                    viewport = vp,
                    scaleMode = TftMediaScaleMode.CENTER_CROP,
                    outPixels = freshOut,
                    canvasW = canvasW,
                    canvasH = canvasH,
                    scratch = null
                )
                val reusedPlacement = TftYuvViewportSampler.sampleIntoPixels(
                    planes = planes,
                    rotationDegrees = rot,
                    viewport = vp,
                    scaleMode = TftMediaScaleMode.CENTER_CROP,
                    outPixels = reusedOut,
                    canvasW = canvasW,
                    canvasH = canvasH,
                    scratch = scratch
                )
                assertEquals("placement mismatch w=$w h=$h rot=$rot", freshPlacement, reusedPlacement)
                for (i in freshOut.indices) {
                    assertEquals("pixel mismatch at $i w=$w h=$h rot=$rot", freshOut[i], reusedOut[i])
                }
            }
        }
    }

    @Test
    fun `detectMediaType handles standard MIMEs and octet-stream extension fallbacks`() {
        assertEquals(
            TftMediaViewportConfig.MEDIA_TYPE_VIDEO,
            TftMediaFrameComposer.detectMediaType("video/mp4", "clip.mp4")
        )
        assertEquals(
            TftMediaViewportConfig.MEDIA_TYPE_VIDEO,
            TftMediaFrameComposer.detectMediaType("video/x-matroska", "ride.mkv")
        )
        assertEquals(
            TftMediaViewportConfig.MEDIA_TYPE_VIDEO,
            TftMediaFrameComposer.detectMediaType("application/octet-stream", "ride_night.MKV")
        )
        assertEquals(
            TftMediaViewportConfig.MEDIA_TYPE_VIDEO,
            TftMediaFrameComposer.detectMediaType(null, "intro.webm")
        )
        assertEquals(
            TftMediaViewportConfig.MEDIA_TYPE_IMAGE,
            TftMediaFrameComposer.detectMediaType("image/jpeg", "wallpaper.jpg")
        )
        assertEquals(
            TftMediaViewportConfig.MEDIA_TYPE_IMAGE,
            TftMediaFrameComposer.detectMediaType("image/png", "bike.png")
        )
        assertEquals(
            TftMediaViewportConfig.MEDIA_TYPE_IMAGE,
            TftMediaFrameComposer.detectMediaType("application/octet-stream", "unknown.bin")
        )
    }

    private fun assertRgbNear(expR: Int, expG: Int, expB: Int, argb: Int, tolerance: Int = 4) {
        val r = (argb ushr 16) and 0xFF
        val g = (argb ushr 8) and 0xFF
        val b = argb and 0xFF
        assertTrue(
            "expected RGB($expR,$expG,$expB) +/- $tolerance but got RGB($r,$g,$b)",
            abs(r - expR) <= tolerance && abs(g - expG) <= tolerance && abs(b - expB) <= tolerance
        )
    }
}
