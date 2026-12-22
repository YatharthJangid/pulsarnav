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
 * Reusable heap scratch storage for [TftYuvViewportSampler.sampleIntoPixels].
 *
 * Keeps per-frame YUV bulk copies and coordinate lookup tables off the GC heap and skips
 * re-clearing black shroud pixels when the destination rect and `outPixels` reference are unchanged.
 */
class YuvScratchBuffers {
    internal var yBytes: ByteArray = ByteArray(0)
    internal var uBytes: ByteArray = ByteArray(0)
    internal var vBytes: ByteArray = ByteArray(0)
    internal var xCoords: IntArray = IntArray(0)
    internal var yCoords: IntArray = IntArray(0)
    internal var lastDstLeft: Int = -1
    internal var lastDstTop: Int = -1
    internal var lastDstRight: Int = -1
    internal var lastDstBottom: Int = -1
    internal var lastCanvasW: Int = -1
    internal var lastCanvasH: Int = -1
    internal var lastOutPixels: IntArray? = null

    internal fun copyPlaneY(buf: ByteBuffer, len: Int): ByteArray {
        val arr = if (yBytes.size >= len) yBytes else ByteArray(len).also { yBytes = it }
        buf.duplicate().get(arr, 0, len)
        return arr
    }

    internal fun copyPlaneU(buf: ByteBuffer, len: Int): ByteArray {
        val arr = if (uBytes.size >= len) uBytes else ByteArray(len).also { uBytes = it }
        buf.duplicate().get(arr, 0, len)
        return arr
    }

    internal fun copyPlaneV(buf: ByteBuffer, len: Int): ByteArray {
        val arr = if (vBytes.size >= len) vBytes else ByteArray(len).also { vBytes = it }
        buf.duplicate().get(arr, 0, len)
        return arr
    }

    internal fun ensureXCoords(size: Int): IntArray {
        return if (xCoords.size >= size) xCoords else IntArray(size).also { xCoords = it }
    }

    internal fun ensureYCoords(size: Int): IntArray {
        return if (yCoords.size >= size) yCoords else IntArray(size).also { yCoords = it }
    }
}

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
     *
     * Pass a reusable [scratch] instance in hot video loops to bulk-copy each Y/U/V plane once
     * into heap `ByteArray`s, reuse coordinate lookup tables, eliminate per-pixel allocations,
     * and skip redundant border fills when `dstRect` and [outPixels] are unchanged.
     */
    fun sampleIntoPixels(
        planes: YuvFramePlanes,
        rotationDegrees: Int,
        viewport: IntRect,
        scaleMode: TftMediaScaleMode,
        outPixels: IntArray,
        canvasW: Int = TftWifiProtocol.TFT_WIDTH,
        canvasH: Int = TftWifiProtocol.TFT_HEIGHT,
        scratch: YuvScratchBuffers? = null
    ): TftCropPlacement {
        if (planes.width <= 0 || planes.height <= 0 || outPixels.isEmpty() || canvasW <= 0 || canvasH <= 0) {
            if (outPixels.isNotEmpty()) {
                Arrays.fill(outPixels, BLACK_ARGB)
            }
            if (scratch != null) {
                scratch.lastOutPixels = null
            }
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

        val dst = placement.dstRect
        val src = placement.srcRect
        val dstLeft = dst.left.coerceIn(0, canvasW - 1)
        val dstTop = dst.top.coerceIn(0, canvasH - 1)
        val dstRight = dst.right.coerceIn(dstLeft + 1, canvasW)
        val dstBottom = dst.bottom.coerceIn(dstTop + 1, canvasH)

        val needBorderClear = scratch == null ||
            scratch.lastOutPixels !== outPixels ||
            scratch.lastCanvasW != canvasW ||
            scratch.lastCanvasH != canvasH ||
            scratch.lastDstLeft != dstLeft ||
            scratch.lastDstTop != dstTop ||
            scratch.lastDstRight != dstRight ||
            scratch.lastDstBottom != dstBottom

        val yBuf = planes.y.buffer
        val uBuf = planes.u.buffer
        val vBuf = planes.v.buffer
        val yLen = yBuf.remaining()
        val uLen = uBuf.remaining()
        val vLen = vBuf.remaining()

        if (yBuf.limit() <= 0 || yLen <= 0 ||
            uBuf.limit() <= 0 || uLen <= 0 ||
            vBuf.limit() <= 0 || vLen <= 0
        ) {
            Arrays.fill(outPixels, BLACK_ARGB)
            if (scratch != null) {
                scratch.lastOutPixels = outPixels
                scratch.lastDstLeft = -1
            }
            return placement
        }

        if (needBorderClear) {
            Arrays.fill(outPixels, BLACK_ARGB)
            if (scratch != null) {
                scratch.lastOutPixels = outPixels
                scratch.lastCanvasW = canvasW
                scratch.lastCanvasH = canvasH
                scratch.lastDstLeft = dstLeft
                scratch.lastDstTop = dstTop
                scratch.lastDstRight = dstRight
                scratch.lastDstBottom = dstBottom
            }
        }

        val activeScratch = scratch ?: YuvScratchBuffers()
        val yArr = activeScratch.copyPlaneY(yBuf, yLen)
        val uArr = activeScratch.copyPlaneU(uBuf, uLen)
        val vArr = activeScratch.copyPlaneV(vBuf, vLen)
        val yMaxIdx = yLen - 1
        val uMaxIdx = uLen - 1
        val vMaxIdx = vLen - 1

        val dstW = (dstRight - dstLeft).coerceAtLeast(1)
        val dstH = (dstBottom - dstTop).coerceAtLeast(1)
        val srcW = src.width
        val srcH = src.height
        val srcLeft = src.left
        val srcTop = src.top
        val cropLeft = safeCrop.left
        val cropTop = safeCrop.top
        val cropRightMax = safeCrop.right - 1
        val cropBottomMax = safeCrop.bottom - 1
        val cw = safeCrop.width
        val ch = safeCrop.height

        val yRowStride = planes.y.rowStride.coerceAtLeast(1)
        val yPixStride = planes.y.pixelStride.coerceAtLeast(1)
        val uRowStride = planes.u.rowStride.coerceAtLeast(1)
        val uPixStride = planes.u.pixelStride.coerceAtLeast(1)
        val vRowStride = planes.v.rowStride.coerceAtLeast(1)
        val vPixStride = planes.v.pixelStride.coerceAtLeast(1)
        val outMaxIdx = outPixels.size

        val xTable = activeScratch.ensureXCoords(dstW)
        val yTable = activeScratch.ensureYCoords(dstH)

        // Hoist coordinate mapping into 1D lookup tables once per frame (zero per-pixel allocations).
        if (rot == 0 || rot == 180) {
            if (rot == 0) {
                for (dx in 0 until dstW) {
                    val dispX = srcLeft + ((dx.toLong() * srcW) / dstW).toInt()
                    xTable[dx] = (cropLeft + dispX).coerceIn(cropLeft, cropRightMax)
                }
                for (dy in 0 until dstH) {
                    val dispY = srcTop + ((dy.toLong() * srcH) / dstH).toInt()
                    yTable[dy] = (cropTop + dispY).coerceIn(cropTop, cropBottomMax)
                }
            } else {
                for (dx in 0 until dstW) {
                    val dispX = srcLeft + ((dx.toLong() * srcW) / dstW).toInt()
                    xTable[dx] = (cropLeft + (cw - 1 - dispX)).coerceIn(cropLeft, cropRightMax)
                }
                for (dy in 0 until dstH) {
                    val dispY = srcTop + ((dy.toLong() * srcH) / dstH).toInt()
                    yTable[dy] = (cropTop + (ch - 1 - dispY)).coerceIn(cropTop, cropBottomMax)
                }
            }

            for (dy in 0 until dstH) {
                val outRow = (dstTop + dy) * canvasW
                if (outRow >= outMaxIdx) break
                val rawY = yTable[dy]
                val yRowOff = rawY * yRowStride
                val uvY = rawY shr 1
                val uRowOff = uvY * uRowStride
                val vRowOff = uvY * vRowStride
                var outIdx = outRow + dstLeft
                val outEnd = (outRow + dstRight).coerceAtMost(outMaxIdx)

                var dx = 0
                while (outIdx < outEnd) {
                    val rawX = xTable[dx]
                    var yIdx = yRowOff + rawX * yPixStride
                    if (yIdx < 0) yIdx = 0 else if (yIdx > yMaxIdx) yIdx = yMaxIdx
                    val uvX = rawX shr 1
                    var uIdx = uRowOff + uvX * uPixStride
                    if (uIdx < 0) uIdx = 0 else if (uIdx > uMaxIdx) uIdx = uMaxIdx
                    var vIdx = vRowOff + uvX * vPixStride
                    if (vIdx < 0) vIdx = 0 else if (vIdx > vMaxIdx) vIdx = vMaxIdx

                    var yVal = (yArr[yIdx].toInt() and 0xFF) - 16
                    if (yVal < 0) yVal = 0
                    val uVal = (uArr[uIdx].toInt() and 0xFF) - 128
                    val vVal = (vArr[vIdx].toInt() and 0xFF) - 128
                    val y1192 = 1192 * yVal
                    var r = (y1192 + 1634 * vVal) shr 10
                    var g = (y1192 - 833 * vVal - 400 * uVal) shr 10
                    var b = (y1192 + 2066 * uVal) shr 10
                    if (r < 0) r = 0 else if (r > 255) r = 255
                    if (g < 0) g = 0 else if (g > 255) g = 255
                    if (b < 0) b = 0 else if (b > 255) b = 255
                    outPixels[outIdx] = BLACK_ARGB or (r shl 16) or (g shl 8) or b

                    dx++
                    outIdx++
                }
            }
        } else {
            // Rotated 90° or 270°: output X indexes rawY, output Y indexes rawX.
            if (rot == 90) {
                for (dx in 0 until dstW) {
                    val dispX = srcLeft + ((dx.toLong() * srcW) / dstW).toInt()
                    xTable[dx] = (cropTop + (ch - 1 - dispX)).coerceIn(cropTop, cropBottomMax)
                }
                for (dy in 0 until dstH) {
                    val dispY = srcTop + ((dy.toLong() * srcH) / dstH).toInt()
                    yTable[dy] = (cropLeft + dispY).coerceIn(cropLeft, cropRightMax)
                }
            } else {
                for (dx in 0 until dstW) {
                    val dispX = srcLeft + ((dx.toLong() * srcW) / dstW).toInt()
                    xTable[dx] = (cropTop + dispX).coerceIn(cropTop, cropBottomMax)
                }
                for (dy in 0 until dstH) {
                    val dispY = srcTop + ((dy.toLong() * srcH) / dstH).toInt()
                    yTable[dy] = (cropLeft + (cw - 1 - dispY)).coerceIn(cropLeft, cropRightMax)
                }
            }

            for (dy in 0 until dstH) {
                val outRow = (dstTop + dy) * canvasW
                if (outRow >= outMaxIdx) break
                val rawX = yTable[dy]
                val yColOff = rawX * yPixStride
                val uvX = rawX shr 1
                val uColOff = uvX * uPixStride
                val vColOff = uvX * vPixStride
                var outIdx = outRow + dstLeft
                val outEnd = (outRow + dstRight).coerceAtMost(outMaxIdx)

                var dx = 0
                while (outIdx < outEnd) {
                    val rawY = xTable[dx]
                    var yIdx = rawY * yRowStride + yColOff
                    if (yIdx < 0) yIdx = 0 else if (yIdx > yMaxIdx) yIdx = yMaxIdx
                    val uvY = rawY shr 1
                    var uIdx = uvY * uRowStride + uColOff
                    if (uIdx < 0) uIdx = 0 else if (uIdx > uMaxIdx) uIdx = uMaxIdx
                    var vIdx = uvY * vRowStride + vColOff
                    if (vIdx < 0) vIdx = 0 else if (vIdx > vMaxIdx) vIdx = vMaxIdx

                    var yVal = (yArr[yIdx].toInt() and 0xFF) - 16
                    if (yVal < 0) yVal = 0
                    val uVal = (uArr[uIdx].toInt() and 0xFF) - 128
                    val vVal = (vArr[vIdx].toInt() and 0xFF) - 128
                    val y1192 = 1192 * yVal
                    var r = (y1192 + 1634 * vVal) shr 10
                    var g = (y1192 - 833 * vVal - 400 * uVal) shr 10
                    var b = (y1192 + 2066 * uVal) shr 10
                    if (r < 0) r = 0 else if (r > 255) r = 255
                    if (g < 0) g = 0 else if (g > 255) g = 255
                    if (b < 0) b = 0 else if (b > 255) b = 255
                    outPixels[outIdx] = BLACK_ARGB or (r shl 16) or (g shl 8) or b

                    dx++
                    outIdx++
                }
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
