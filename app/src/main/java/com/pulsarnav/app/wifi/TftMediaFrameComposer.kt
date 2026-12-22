package com.pulsarnav.app.wifi

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.Typeface
import java.io.ByteArrayOutputStream
import java.util.Locale
import kotlin.math.abs
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Visible safe-viewport presets matching the Bajaj Pulsar NS400Z 800×480 TFT bezel geometry
 * defined in [TftWifiProtocol].
 */
enum class TftMediaViewportPreset(
    val key: String,
    val label: String,
    val rect: IntRect
) {
    /** Asymmetrical left cockpit window (414×254) clearing the OEM top bar and right speedo shroud. */
    LEFT_COCKPIT(
        key = "left_cockpit",
        label = "Left Cockpit (414×254)",
        rect = IntRect(
            left = TftWifiProtocol.NS400Z_SAFE_LEFT,
            top = TftWifiProtocol.NS400Z_SAFE_TOP,
            right = 448,
            bottom = 320
        )
    ),

    /** Widest unobstructed upper strip (750×208) strictly above the speedo/tachometer shroud. */
    TOP_PANORAMA(
        key = "top_panorama",
        label = "Top Panorama (750×208)",
        rect = IntRect(
            left = TftWifiProtocol.NS400Z_SAFE_LEFT,
            top = TftWifiProtocol.NS400Z_SAFE_TOP,
            right = TftWifiProtocol.NS400Z_SAFE_RIGHT,
            bottom = TftWifiProtocol.NS400Z_SAFE_BOTTOM
        )
    ),

    /** Full-bleed 800×480 TFT canvas (OEM overlays will sit on top where drawn by firmware). */
    FULL_CANVAS(
        key = "full_canvas",
        label = "Full 800×480",
        rect = IntRect(
            left = 0,
            top = 0,
            right = TftWifiProtocol.TFT_WIDTH,
            bottom = TftWifiProtocol.TFT_HEIGHT
        )
    );

    companion object {
        fun fromKey(raw: String?): TftMediaViewportPreset =
            values().firstOrNull { it.key.equals(raw, ignoreCase = true) || it.name.equals(raw, ignoreCase = true) }
                ?: LEFT_COCKPIT
    }
}

/**
 * Aspect-ratio scaling policy for custom photos and video frames (independent of Maps top-biased crop).
 */
enum class TftMediaScaleMode(
    val key: String,
    val label: String
) {
    /** Symmetric 50% center-crop (aspect-fill) covering the full viewport with no distortion. */
    CENTER_CROP(key = "center_crop", label = "Auto Center-Crop"),

    /** Aspect-fit inside the viewport with solid #000000 letterbox/pillarbox margins. */
    FIT_LETTERBOX(key = "fit_letterbox", label = "Fit Letterbox");

    companion object {
        fun fromKey(raw: String?): TftMediaScaleMode =
            values().firstOrNull { it.key.equals(raw, ignoreCase = true) || it.name.equals(raw, ignoreCase = true) }
                ?: CENTER_CROP
    }
}

/**
 * Video playback frame-rate cap paired with a safe per-frame JPEG byte budget so higher
 * FPS presets stay inside the NS400Z cluster's 550 µs/packet UDP pacing envelope.
 */
enum class TftMediaFpsPreset(
    val key: String,
    val fps: Int,
    val frameIntervalUs: Long,
    val targetJpegBytes: Int,
    val label: String
) {
    FPS_15("15", 15, 66_667L, 22_000, "15 FPS (Safe • Sharp)"),
    FPS_20("20", 20, 50_000L, 18_000, "20 FPS (Balanced)"),
    FPS_24("24", 24, 41_667L, 15_000, "24 FPS (Smooth)"),
    FPS_30("30", 30, 33_333L, 12_000, "30 FPS (Max • Lower Detail)");

    companion object {
        fun fromKey(raw: String?): TftMediaFpsPreset {
            val clean = raw?.trim()
            return values().firstOrNull {
                it.key.equals(clean, ignoreCase = true) || it.name.equals(clean, ignoreCase = true)
            } ?: FPS_15
        }
    }
}

/**
 * Configuration snapshot passed to [TftFrameProducer] implementations (static image and video).
 */
data class TftMediaViewportConfig(
    val viewportPreset: TftMediaViewportPreset = TftMediaViewportPreset.LEFT_COCKPIT,
    val scaleMode: TftMediaScaleMode = TftMediaScaleMode.CENTER_CROP,
    val mediaUri: String? = null,
    val mediaType: String = MEDIA_TYPE_IMAGE,
    val fpsPreset: TftMediaFpsPreset = TftMediaFpsPreset.FPS_15
) {
    companion object {
        const val MEDIA_TYPE_IMAGE = "IMAGE"
        const val MEDIA_TYPE_VIDEO = "VIDEO"
    }
}

/**
 * Exact source-to-destination blit rectangles produced by [TftMediaFrameComposer.computePlacement].
 */
data class TftCropPlacement(
    val srcRect: IntRect,
    val dstRect: IntRect
)

/**
 * Immutable JPEG encode result returned by [TftMediaFrameComposer.encodeAdaptiveJpeg].
 */
data class TftEncodedJpeg(
    val bytes: ByteArray,
    val quality: Int
) {
    val byteSize: Int get() = bytes.size
}

/**
 * Pure, unit-testable center-crop / letterbox math and 800×480 RGB_565 canvas compositor
 * for custom media streaming over the Bajaj TFT UDP 5556 pipeline.
 */
object TftMediaFrameComposer {

    private const val ASPECT_EPSILON = 0.001f

    /**
     * Computes exact [TftCropPlacement] rectangles for drawing a `srcW × srcH` frame into
     * [viewport] using either symmetric 50% [TftMediaScaleMode.CENTER_CROP] or aspect-preserving
     * [TftMediaScaleMode.FIT_LETTERBOX].
     *
     * Intentionally pure Kotlin (no Android framework dependencies) for JVM unit testing.
     */
    fun computePlacement(
        srcW: Int,
        srcH: Int,
        viewport: IntRect,
        scaleMode: TftMediaScaleMode = TftMediaScaleMode.CENTER_CROP
    ): TftCropPlacement {
        val w = srcW.coerceAtLeast(1)
        val h = srcH.coerceAtLeast(1)
        val vpW = viewport.width
        val vpH = viewport.height

        return when (scaleMode) {
            TftMediaScaleMode.CENTER_CROP -> {
                val srcAspect = w.toFloat() / h.toFloat()
                val vpAspect = vpW.toFloat() / vpH.toFloat()

                val srcRect = when {
                    abs(srcAspect - vpAspect) <= ASPECT_EPSILON -> IntRect(0, 0, w, h)
                    srcAspect > vpAspect -> {
                        // Source is wider than viewport: trim left and right symmetrically (50% bias).
                        val cropW = (h * vpAspect).roundToInt().coerceIn(1, w)
                        val left = ((w - cropW) / 2).coerceIn(0, w - cropW)
                        IntRect(left, 0, left + cropW, h)
                    }
                    else -> {
                        // Source is taller than viewport: trim top and bottom symmetrically (50% bias).
                        val cropH = (w / vpAspect).roundToInt().coerceIn(1, h)
                        val top = ((h - cropH) / 2).coerceIn(0, h - cropH)
                        IntRect(0, top, w, top + cropH)
                    }
                }
                TftCropPlacement(srcRect = srcRect, dstRect = viewport)
            }

            TftMediaScaleMode.FIT_LETTERBOX -> {
                val scale = min(vpW.toFloat() / w.toFloat(), vpH.toFloat() / h.toFloat())
                val drawW = (w * scale).roundToInt().coerceIn(1, vpW)
                val drawH = (h * scale).roundToInt().coerceIn(1, vpH)
                val left = viewport.left + (vpW - drawW) / 2
                val top = viewport.top + (vpH - drawH) / 2
                TftCropPlacement(
                    srcRect = IntRect(0, 0, w, h),
                    dstRect = IntRect(left, top, left + drawW, top + drawH)
                )
            }
        }
    }

    private val VIDEO_EXTENSIONS = setOf("mp4", "mkv", "webm", "mov", "m4v")

    /**
     * Determines whether a picked document represents a video or static image using its
     * resolved MIME type first, falling back to the display name extension (e.g. `.mkv`
     * reported as `application/octet-stream` by some OEM file managers).
     */
    fun detectMediaType(mimeType: String?, displayName: String?): String {
        val cleanMime = mimeType?.trim()?.lowercase(Locale.US).orEmpty()
        if (cleanMime.startsWith("video/")) return TftMediaViewportConfig.MEDIA_TYPE_VIDEO
        if (cleanMime.startsWith("image/")) return TftMediaViewportConfig.MEDIA_TYPE_IMAGE
        val ext = displayName
            ?.substringBefore('?')
            ?.substringAfterLast('/')
            ?.substringAfterLast('.', missingDelimiterValue = "")
            ?.trim()
            ?.lowercase(Locale.US)
            .orEmpty()
        return if (ext in VIDEO_EXTENSIONS) {
            TftMediaViewportConfig.MEDIA_TYPE_VIDEO
        } else {
            TftMediaViewportConfig.MEDIA_TYPE_IMAGE
        }
    }

    /**
     * Paints the entire target canvas solid `#000000` (so occluded shroud areas compress cheaply
     * beneath the 30,000-byte UDP JPEG ceiling) and blits [srcBitmap] with bilinear filtering.
     */
    fun compositeIntoTarget(
        srcBitmap: Bitmap,
        dstCanvas: Canvas,
        preset: TftMediaViewportPreset,
        scaleMode: TftMediaScaleMode,
        filterPaint: Paint,
        srcRectTmp: Rect,
        dstRectTmp: Rect
    ): TftCropPlacement {
        val placement = computePlacement(
            srcW = srcBitmap.width,
            srcH = srcBitmap.height,
            viewport = preset.rect,
            scaleMode = scaleMode
        )
        // Clear full 800×480 canvas to pure black for minimal JPEG entropy outside the safe viewport.
        dstCanvas.drawColor(Color.BLACK)
        val src = placement.srcRect
        val dst = placement.dstRect
        srcRectTmp.set(src.left, src.top, src.right, src.bottom)
        dstRectTmp.set(dst.left, dst.top, dst.right, dst.bottom)
        dstCanvas.drawBitmap(srcBitmap, srcRectTmp, dstRectTmp, filterPaint)
        return placement
    }

    /**
     * Renders a dark status placeholder card strictly inside [preset]'s safe viewport
     * with solid `#000000` shroud masking outside.
     */
    fun drawPlaceholderCard(
        canvas: Canvas,
        preset: TftMediaViewportPreset,
        title: String,
        subtitle: String
    ) {
        canvas.drawColor(Color.BLACK)
        val vp = preset.rect
        val cardRect = RectF(
            vp.left.toFloat() + 6f,
            vp.top.toFloat() + 6f,
            vp.right.toFloat() - 6f,
            vp.bottom.toFloat() - 6f
        )
        val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.rgb(20, 22, 28)
            style = Paint.Style.FILL
        }
        val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.rgb(64, 72, 88)
            style = Paint.Style.STROKE
            strokeWidth = 2f
        }
        val titlePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.rgb(240, 244, 248)
            textAlign = Paint.Align.CENTER
            textSize = 20f
            typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
        }
        val subPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.rgb(156, 166, 184)
            textAlign = Paint.Align.CENTER
            textSize = 14f
        }
        canvas.drawRoundRect(cardRect, 14f, 14f, bgPaint)
        canvas.drawRoundRect(cardRect, 14f, 14f, strokePaint)
        val cx = cardRect.centerX()
        val cy = cardRect.centerY()
        canvas.drawText(title, cx, cy - 6f, titlePaint)
        canvas.drawText(subtitle, cx, cy + 20f, subPaint)
    }

    /**
     * Compresses [bitmap] into a standalone JPEG `ByteArray` strictly under
     * [TftWifiProtocol.UDP_MAX_JPEG_BYTES] (30,000 bytes), targeting [TftWifiProtocol.UDP_TARGET_JPEG_BYTES]
     * (22,000 bytes) for reliable Wi-Fi delivery.
     */
    fun encodeAdaptiveJpeg(
        bitmap: Bitmap,
        initialQuality: Int = 78,
        outputBuffer: ByteArrayOutputStream = ByteArrayOutputStream(32_768),
        allowStepUp: Boolean = true,
        singlePassIfUnderMax: Boolean = false
    ): TftEncodedJpeg? {
        var quality = initialQuality.coerceIn(TftWifiProtocol.UDP_MIN_JPEG_QUALITY, 95)
        var size = compressOnce(bitmap, quality, outputBuffer)

        if (singlePassIfUnderMax && size in 1 until TftWifiProtocol.UDP_MAX_JPEG_BYTES) {
            return TftEncodedJpeg(outputBuffer.toByteArray(), quality)
        }

        // For static images with headroom below target, step up once for crisper detail.
        if (allowStepUp && size < TftWifiProtocol.UDP_TARGET_JPEG_BYTES - 5_000 && quality < 92) {
            val higherQ = (quality + 12).coerceAtMost(92)
            val prevBytes = outputBuffer.toByteArray()
            val prevQ = quality
            val higherSize = compressOnce(bitmap, higherQ, outputBuffer)
            if (higherSize <= TftWifiProtocol.UDP_TARGET_JPEG_BYTES) {
                return TftEncodedJpeg(outputBuffer.toByteArray(), higherQ)
            }
            if (higherSize < TftWifiProtocol.UDP_MAX_JPEG_BYTES) {
                return TftEncodedJpeg(outputBuffer.toByteArray(), higherQ)
            }
            return TftEncodedJpeg(prevBytes, prevQ)
        }

        // Step down proportionally until strictly under target/max caps.
        var attempts = 0
        while (size > TftWifiProtocol.UDP_TARGET_JPEG_BYTES && attempts < 4 && quality > TftWifiProtocol.UDP_MIN_JPEG_QUALITY) {
            val nextQ = TftUdpFrameEncoder.computeRetryQuality(quality, size)
                .coerceIn(TftWifiProtocol.UDP_MIN_JPEG_QUALITY, quality - 4)
            val candidateSize = compressOnce(bitmap, nextQ, outputBuffer)
            quality = nextQ
            size = candidateSize
            attempts++
        }

        if (size >= TftWifiProtocol.UDP_MAX_JPEG_BYTES) {
            for (emergencyQ in intArrayOf(22, 18, 16, 12)) {
                size = compressOnce(bitmap, emergencyQ, outputBuffer)
                quality = emergencyQ
                if (size < TftWifiProtocol.UDP_MAX_JPEG_BYTES) break
            }
        }

        if (size <= 0 || size >= TftWifiProtocol.UDP_MAX_JPEG_BYTES) {
            return null
        }
        return TftEncodedJpeg(outputBuffer.toByteArray(), quality)
    }

    private fun compressOnce(bitmap: Bitmap, quality: Int, out: ByteArrayOutputStream): Int {
        out.reset()
        bitmap.compress(Bitmap.CompressFormat.JPEG, quality, out)
        return out.size()
    }
}
