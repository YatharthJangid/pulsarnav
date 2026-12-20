package com.pulsarnav.app.wifi

import java.nio.ByteBuffer
import java.util.Arrays

/**
 * Pure-JVM representation of a single Y/U/V plane from a flexible YUV420 frame
 * (planar I420/YV12 with `pixelStride = 1` or semi-planar NV12/NV21 with `pixelStride = 2`).
 */
data class YuvPlaneData(
    val buffer: ByteBuffer,
    val rowStride: Int,
    val pixelStride: Int
)

/**
 * Pure-JVM wrapper around a decoded YUV420 frame and its valid [cropRect] (exclusive right/bottom).
 */
data class YuvFramePlanes(
    val y: YuvPlaneData,
    val u: YuvPlaneData,
    val v: YuvPlaneData,
    val width: Int,
    val height: Int,
    val cropRect: IntRect = IntRect(0, 0, width, height)
)

/**
 * Pure-Kotlin direct YUV420 -> safe-viewport ARGB sampler (no Android dependencies, no
 * full-resolution intermediate Bitmap allocation).
 *
 * Maps destination pixels inside [TftMediaFrameComposer.computePlacement]'s `dstRect` back
 * through video rotation (`0`/`90`/`180`/`270`) and `cropRect` so 16-pixel-aligned hardware
 * decoder buffers (e.g. `1088` rows for `1080p`) never leak green padding bars.
 */
object TftYuvViewportSampler {

    const val BLACK_ARGB: Int = 0xFF000000.toInt()

    fun normalizeRotationDegrees(rawRotation: Int): Int {
        val mod = ((rawRotation % 360) + 360) % 360
        return when {
            mod < 45 || mod >= 315 -> 0
            mod < 135 -> 90
            mod < 225 -> 180
            else -> 270
        }
    }

    fun displayDimensions(cropW: Int, cropH: Int, rotationDegrees: Int): IntSize {
        val rot = normalizeRotationDegrees(rotationDegrees)
        val safeW = cropW.coerceAtLeast(1)
        val safeH = cropH.coerceAtLeast(1)
        return if (rot == 90 || rot == 270) IntSize(safeH, safeW) else IntSize(safeW, safeH)
    }

    /**
     * Maps upright display coordinates (`dispX`, `dispY`) inside the rotated `cropRect`
     * back to raw Y-plane coordinates inside [cropRect].
     */
    fun mapDisplayToRawPixel(
        dispX: Int,
        dispY: Int,
        cropRect: IntRect,
        rotationDegrees: Int
    ): Pair<Int, Int> {
        val cw = cropRect.width
        val ch = cropRect.height
        val rot = normalizeRotationDegrees(rotationDegrees)
        val relX: Int
        val relY: Int
        when (rot) {
            90 -> {
                // Forward clockwise 90°: dispX = ch - 1 - rawY, dispY = rawX.
                relX = dispY
                relY = ch - 1 - dispX
            }
            180 -> {
                relX = cw - 1 - dispX
                relY = ch - 1 - dispY
            }
            270 -> {
                // Forward clockwise 270° (CCW 90°): dispX = rawY, dispY = cw - 1 - rawX.
                relX = cw - 1 - dispY
                relY = dispX
            }
            else -> {
                relX = dispX
                relY = dispY
            }
        }
        val rawX = (cropRect.left + relX).coerceIn(cropRect.left, cropRect.right - 1)
        val rawY = (cropRect.top + relY).coerceIn(cropRect.top, cropRect.bottom - 1)
        return rawX to rawY
    }

    /**
     * BT.601 limited-range (studio-swing: Y 16..235, U/V 16..240) YUV -> packed ARGB conversion.
     */
    fun yuvToArgb(yRaw: Int, uRaw: Int, vRaw: Int): Int {
        val y = (yRaw - 16).coerceAtLeast(0)
        val u = uRaw - 128
        val v = vRaw - 128
        val y1192 = 1192 * y
        val r = ((y1192 + 1634 * v) shr 10).coerceIn(0, 255)
        val g = ((y1192 - 833 * v - 400 * u) shr 10).coerceIn(0, 255)
        val b = ((y1192 + 2066 * u) shr 10).coerceIn(0, 255)
        return BLACK_ARGB or (r shl 16) or (g shl 8) or b
    }

    /**
     * Samples [planes] directly into [outPixels] (`canvasW × canvasH`), clearing all pixels
     * outside `dstRect` to solid `#000000` for minimal JPEG entropy over UDP 5556.
     */
    fun sampleIntoPixels(
        planes: YuvFramePlanes,
        rotationDegrees: Int,
        viewport: IntRect,
        scaleMode: TftMediaScaleMode,
        outPixels: IntArray,
        canvasW: Int = TftWifiProtocol.TFT_WIDTH,
        canvasH: Int = TftWifiProtocol.TFT_HEIGHT
    ): TftCropPlacement {
        Arrays.fill(outPixels, BLACK_ARGB)

        if (planes.width <= 0 || planes.height <= 0 || outPixels.isEmpty()) {
            return TftCropPlacement(IntRect(0, 0, 1, 1), viewport)
        }

        val safeCrop = sanitizeCropRect(planes.cropRect, planes.width, planes.height)
        val rot = normalizeRotationDegrees(rotationDegrees)
        val dispSize = displayDimensions(safeCrop.width, safeCrop.height, rot)
        val placement = TftMediaFrameComposer.computePlacement(
            srcW = dispSize.width,
            srcH = dispSize.height,
            viewport = viewport,
            scaleMode = scaleMode
        )

        val yBuf = planes.y.buffer
        val uBuf = planes.u.buffer
        val vBuf = planes.v.buffer
        if (yBuf.limit() <= 0 || yBuf.remaining() <= 0 ||
            uBuf.limit() <= 0 || uBuf.remaining() <= 0 ||
            vBuf.limit() <= 0 || vBuf.remaining() <= 0
        ) {
            return placement
        }

        val dst = placement.dstRect
        val src = placement.srcRect
        val dstLeft = dst.left.coerceIn(0, canvasW - 1)
        val dstTop = dst.top.coerceIn(0, canvasH - 1)
        val dstRight = dst.right.coerceIn(dstLeft + 1, canvasW)
        val dstBottom = dst.bottom.coerceIn(dstTop + 1, canvasH)
        val dstW = (dstRight - dstLeft).coerceAtLeast(1)
        val dstH = (dstBottom - dstTop).coerceAtLeast(1)
        val srcW = src.width
        val srcH = src.height
        val srcLeft = src.left
        val srcTop = src.top

        val yRowStride = planes.y.rowStride.coerceAtLeast(1)
        val yPixStride = planes.y.pixelStride.coerceAtLeast(1)
        val uRowStride = planes.u.rowStride.coerceAtLeast(1)
        val uPixStride = planes.u.pixelStride.coerceAtLeast(1)
        val vRowStride = planes.v.rowStride.coerceAtLeast(1)
        val vPixStride = planes.v.pixelStride.coerceAtLeast(1)
        // Respect non-zero ByteBuffer.position() without per-frame slice() allocations.
        val yBasePos = yBuf.position()
        val uBasePos = uBuf.position()
        val vBasePos = vBuf.position()
        val yMaxIdx = (yBuf.limit() - 1).coerceAtLeast(yBasePos)
        val uMaxIdx = (uBuf.limit() - 1).coerceAtLeast(uBasePos)
        val vMaxIdx = (vBuf.limit() - 1).coerceAtLeast(vBasePos)
        val outMaxIdx = outPixels.size

        for (y in dstTop until dstBottom) {
            val dispY = srcTop + (((y - dstTop).toLong() * srcH) / dstH).toInt()
            val rowOffset = y * canvasW
            if (rowOffset >= outMaxIdx) break
            for (x in dstLeft until dstRight) {
                val outIdx = rowOffset + x
                if (outIdx >= outMaxIdx) break
                val dispX = srcLeft + (((x - dstLeft).toLong() * srcW) / dstW).toInt()
                val (rawX, rawY) = mapDisplayToRawPixel(dispX, dispY, safeCrop, rot)

                val yIdx = (yBasePos + rawY * yRowStride + rawX * yPixStride).coerceIn(yBasePos, yMaxIdx)
                val uvX = rawX shr 1
                val uvY = rawY shr 1
                val uIdx = (uBasePos + uvY * uRowStride + uvX * uPixStride).coerceIn(uBasePos, uMaxIdx)
                val vIdx = (vBasePos + uvY * vRowStride + uvX * vPixStride).coerceIn(vBasePos, vMaxIdx)

                val yVal = yBuf.get(yIdx).toInt() and 0xFF
                val uVal = uBuf.get(uIdx).toInt() and 0xFF
                val vVal = vBuf.get(vIdx).toInt() and 0xFF

                outPixels[outIdx] = yuvToArgb(yVal, uVal, vVal)
            }
        }
        return placement
    }

    private fun sanitizeCropRect(crop: IntRect, frameW: Int, frameH: Int): IntRect {
        val safeW = frameW.coerceAtLeast(1)
        val safeH = frameH.coerceAtLeast(1)
        val left = crop.left.coerceIn(0, safeW - 1)
        val top = crop.top.coerceIn(0, safeH - 1)
        val right = crop.right.coerceIn(left + 1, safeW)
        val bottom = crop.bottom.coerceIn(top + 1, safeH)
        return IntRect(left, top, right, bottom)
    }
}
