package com.pulsarnav.app.wifi

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ImageDecoder
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Rect
import android.media.ExifInterface
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.util.Log
import java.io.ByteArrayOutputStream
import kotlin.math.max
import kotlin.math.roundToInt

/**
 * Contract for pluggable TFT 800×480 frame producers (static wallpaper in Phase 1;
 * MP4/MKV MediaCodec video decoder in Phase 2).
 *
 * Implementations emit JPEG-encoded frames strictly under [TftWifiProtocol.UDP_MAX_JPEG_BYTES]
 * on a background thread and release all codec/thread/bitmap resources in [stop].
 */
interface TftFrameProducer {
    fun start(
        config: TftMediaViewportConfig,
        onEncodedFrame: (jpeg: ByteArray, quality: Int, byteSize: Int) -> Unit,
        onError: (String) -> Unit
    )

    fun updateConfig(config: TftMediaViewportConfig)

    fun refreshNow()

    fun setStreamingPaused(paused: Boolean) {}

    fun stop()
}

/**
 * Static custom wallpaper (JPG/PNG) producer implementing [TftFrameProducer].
 *
 * Decodes the selected `content://` URI off the main thread (using [ImageDecoder] on API 28+
 * with automatic EXIF rotation & subsampling, and [BitmapFactory] + framework [ExifInterface]
 * on API 26–27), composites into an 800×480 RGB_565 canvas via [TftMediaFrameComposer], encodes
 * JPEG **once**, caches the resulting bytes, and re-emits them every 600 ms with zero redundant
 * re-encoding.
 */
class TftCustomMediaController(
    private val context: Context
) : TftFrameProducer {

    companion object {
        private const val TAG = "TftCustomMedia"
        const val STATIC_KEEPALIVE_INTERVAL_MS = 600L
        private const val MAX_DECODE_EDGE_PX = 1200
    }

    private val lifecycleLock = Any()
    private val bitmapLock = Any()
    private var workerThread: HandlerThread? = null
    private var workerHandler: Handler? = null

    @Volatile
    private var running = false
    @Volatile
    private var currentConfig: TftMediaViewportConfig? = null
    @Volatile
    private var frameCallback: ((ByteArray, Int, Int) -> Unit)? = null
    @Volatile
    private var errorCallback: ((String) -> Unit)? = null

    @Volatile
    private var cachedEncoded: TftEncodedJpeg? = null
    @Volatile
    private var streamingPaused = false

    private var targetBitmap: Bitmap? = null
    private var targetCanvas: Canvas? = null
    private val filterPaint = Paint(Paint.FILTER_BITMAP_FLAG or Paint.ANTI_ALIAS_FLAG)
    private val srcRectTmp = Rect()
    private val dstRectTmp = Rect()
    private val jpegBuffer = ByteArrayOutputStream(32_768)

    private val keepaliveRunnable = object : Runnable {
        override fun run() {
            if (!running) return
            emitCachedFrame()
            workerHandler?.postDelayed(this, STATIC_KEEPALIVE_INTERVAL_MS)
        }
    }

    override fun start(
        config: TftMediaViewportConfig,
        onEncodedFrame: (jpeg: ByteArray, quality: Int, byteSize: Int) -> Unit,
        onError: (String) -> Unit
    ) {
        synchronized(lifecycleLock) {
            stopInternalLocked(joinThread = true)
            running = true
            currentConfig = config
            frameCallback = onEncodedFrame
            errorCallback = onError

            val thread = HandlerThread("TftCustomMediaThread").apply { start() }
            val handler = Handler(thread.looper)
            workerThread = thread
            workerHandler = handler

            handler.post {
                if (!running) return@post
                runSafely(config) {
                    loadComposeAndCache(config)
                    emitCachedFrame()
                    handler.postDelayed(keepaliveRunnable, STATIC_KEEPALIVE_INTERVAL_MS)
                }
            }
            Log.i(TAG, "Started custom media producer (preset=${config.viewportPreset}, scale=${config.scaleMode})")
        }
    }

    override fun updateConfig(config: TftMediaViewportConfig) {
        val handler: Handler?
        synchronized(lifecycleLock) {
            if (!running) {
                currentConfig = config
                return
            }
            currentConfig = config
            handler = workerHandler
        }
        handler?.post {
            if (!running) return@post
            runSafely(config) {
                loadComposeAndCache(config)
                emitCachedFrame()
            }
        }
    }

    override fun refreshNow() {
        val handler: Handler?
        synchronized(lifecycleLock) {
            if (!running) return
            handler = workerHandler
        }
        handler?.post {
            if (!running) return@post
            val cfg = currentConfig
            runSafely(cfg) {
                if (cachedEncoded == null && cfg != null) {
                    loadComposeAndCache(cfg)
                }
                emitCachedFrame()
            }
        }
    }

    private inline fun runSafely(config: TftMediaViewportConfig?, block: () -> Unit) {
        try {
            block()
        } catch (t: Throwable) {
            val detail = "${t.javaClass.simpleName}: ${t.message ?: "unknown error"}"
            Log.e(TAG, "Custom image worker caught fatal error: $detail", t)
            try {
                config?.let {
                    encodePlaceholderSafely(it.viewportPreset, "MEDIA UNAVAILABLE", "Re-pick JPG/PNG in Config")
                    emitCachedFrame()
                }
            } catch (_: Throwable) {}
            try {
                errorCallback?.invoke("Photo decode error ($detail)")
            } catch (_: Throwable) {}
        }
    }

    override fun stop() {
        synchronized(lifecycleLock) {
            stopInternalLocked(joinThread = true)
        }
    }

    private fun stopInternalLocked(joinThread: Boolean) {
        running = false
        val oldHandler = workerHandler
        workerHandler = null
        oldHandler?.removeCallbacks(keepaliveRunnable)
        oldHandler?.removeCallbacksAndMessages(null)

        val oldThread = workerThread
        workerThread = null
        try {
            oldThread?.quitSafely()
        } catch (_: Exception) {}

        if (joinThread && oldThread != null &&
            Thread.currentThread() !== oldThread &&
            Looper.myLooper() != Looper.getMainLooper()
        ) {
            try {
                oldThread.join(150L)
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
            }
        }

        frameCallback = null
        errorCallback = null
        cachedEncoded = null
        synchronized(bitmapLock) {
            targetCanvas = null
            try {
                targetBitmap?.recycle()
            } catch (_: Exception) {}
            targetBitmap = null
        }
    }

    private fun emitCachedFrame() {
        if (streamingPaused) return
        val encoded = cachedEncoded ?: return
        val cb = frameCallback ?: return
        cb(encoded.bytes, encoded.quality, encoded.byteSize)
    }

    override fun setStreamingPaused(paused: Boolean) {
        val wasPaused = streamingPaused
        streamingPaused = paused
        if (wasPaused && !paused) {
            refreshNow()
        }
    }

    private fun loadComposeAndCache(config: TftMediaViewportConfig) {
        val uriString = config.mediaUri?.trim().orEmpty()

        if (uriString.isEmpty()) {
            val msg = "No wallpaper selected. Tap Config → Pick Wallpaper (JPG/PNG)."
            encodePlaceholderSafely(config.viewportPreset, "NO WALLPAPER", "Pick JPG/PNG in Config")
            errorCallback?.invoke(msg)
            return
        }

        val uri = try {
            Uri.parse(uriString)
        } catch (_: Exception) {
            null
        }
        if (uri == null) {
            val msg = "Invalid wallpaper URI. Please pick the image again."
            encodePlaceholderSafely(config.viewportPreset, "INVALID MEDIA", "Re-pick JPG/PNG in Config")
            errorCallback?.invoke(msg)
            return
        }

        val srcBitmap = try {
            decodeBitmapFromUri(uri, MAX_DECODE_EDGE_PX)
        } catch (se: SecurityException) {
            Log.w(TAG, "Persisted URI read permission revoked for $uri: ${se.message}")
            null
        } catch (t: Throwable) {
            Log.w(TAG, "Failed decoding custom media $uri: ${t.message}", t)
            null
        }

        val safeSrcBitmap = if (srcBitmap != null && srcBitmap.config == Bitmap.Config.HARDWARE) {
            val copied = try {
                srcBitmap.copy(Bitmap.Config.ARGB_8888, false)
            } catch (_: Throwable) {
                null
            }
            if (!srcBitmap.isRecycled) srcBitmap.recycle()
            copied
        } else {
            srcBitmap
        }

        if (safeSrcBitmap == null) {
            val msg = "Wallpaper unavailable or permission expired. Please re-pick JPG/PNG."
            encodePlaceholderSafely(config.viewportPreset, "MEDIA UNAVAILABLE", "Re-pick JPG/PNG in Config")
            errorCallback?.invoke(msg)
            return
        }

        val encoded: TftEncodedJpeg?
        try {
            encoded = synchronized(bitmapLock) {
                if (!running) return@synchronized null
                val dstBmp = ensureTargetBitmap()
                val dstCanvas = targetCanvas ?: Canvas(dstBmp).also { targetCanvas = it }
                TftMediaFrameComposer.compositeIntoTarget(
                    srcBitmap = safeSrcBitmap,
                    dstCanvas = dstCanvas,
                    preset = config.viewportPreset,
                    scaleMode = config.scaleMode,
                    filterPaint = filterPaint,
                    srcRectTmp = srcRectTmp,
                    dstRectTmp = dstRectTmp
                )
                TftMediaFrameComposer.encodeAdaptiveJpeg(
                    bitmap = dstBmp,
                    initialQuality = 78,
                    outputBuffer = jpegBuffer
                )
            }
        } finally {
            if (!safeSrcBitmap.isRecycled) {
                safeSrcBitmap.recycle()
            }
        }

        if (!running) return
        if (encoded == null) {
            cachedEncoded = null
            errorCallback?.invoke("Wallpaper exceeded the 30 KB TFT UDP frame limit even at minimum quality.")
            return
        }

        cachedEncoded = encoded
        Log.i(
            TAG,
            "Cached custom wallpaper JPEG: ${encoded.byteSize}B (Q=${encoded.quality}, preset=${config.viewportPreset}, scale=${config.scaleMode})"
        )
    }

    private fun encodePlaceholderSafely(
        preset: TftMediaViewportPreset,
        title: String,
        subtitle: String
    ) {
        val encoded = synchronized(bitmapLock) {
            if (!running) return@synchronized null
            val dstBmp = ensureTargetBitmap()
            val dstCanvas = targetCanvas ?: Canvas(dstBmp).also { targetCanvas = it }
            TftMediaFrameComposer.drawPlaceholderCard(dstCanvas, preset, title, subtitle)
            TftMediaFrameComposer.encodeAdaptiveJpeg(dstBmp, initialQuality = 75, outputBuffer = jpegBuffer)
        }
        if (running) {
            cachedEncoded = encoded
        }
    }

    private fun ensureTargetBitmap(): Bitmap {
        return targetBitmap?.takeIf {
            !it.isRecycled && it.width == TftWifiProtocol.TFT_WIDTH && it.height == TftWifiProtocol.TFT_HEIGHT
        } ?: Bitmap.createBitmap(
            TftWifiProtocol.TFT_WIDTH,
            TftWifiProtocol.TFT_HEIGHT,
            Bitmap.Config.RGB_565
        ).also {
            targetBitmap?.recycle()
            targetBitmap = it
            targetCanvas = Canvas(it)
        }
    }

    private fun decodeBitmapFromUri(uri: Uri, maxEdge: Int): Bitmap? {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            decodeWithImageDecoder(uri, maxEdge)
        } else {
            decodeWithBitmapFactory(uri, maxEdge)
        }
    }

    private fun decodeWithImageDecoder(uri: Uri, maxEdge: Int): Bitmap? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.P) return null
        val source = ImageDecoder.createSource(context.contentResolver, uri)
        return ImageDecoder.decodeBitmap(source) { decoder, info, _ ->
            // Software allocation is required so Canvas.drawBitmap() can blit into RGB_565 target.
            decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
            decoder.isMutableRequired = false
            val srcW = info.size.width
            val srcH = info.size.height
            val longest = max(srcW, srcH)
            if (longest > maxEdge && srcW > 0 && srcH > 0) {
                val scale = maxEdge.toFloat() / longest.toFloat()
                val targetW = (srcW * scale).roundToInt().coerceAtLeast(1)
                val targetH = (srcH * scale).roundToInt().coerceAtLeast(1)
                decoder.setTargetSize(targetW, targetH)
            }
        }
    }

    private fun decodeWithBitmapFactory(uri: Uri, maxEdge: Int): Bitmap? {
        val resolver = context.contentResolver
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        resolver.openInputStream(uri)?.use { stream ->
            BitmapFactory.decodeStream(stream, null, bounds)
        } ?: return null

        val srcW = bounds.outWidth
        val srcH = bounds.outHeight
        if (srcW <= 0 || srcH <= 0) return null

        var sampleSize = 1
        while (max(srcW / sampleSize, srcH / sampleSize) > maxEdge * 2) {
            sampleSize *= 2
        }

        val decodeOpts = BitmapFactory.Options().apply {
            inSampleSize = sampleSize
            inPreferredConfig = Bitmap.Config.ARGB_8888
        }
        val decoded = resolver.openInputStream(uri)?.use { stream ->
            BitmapFactory.decodeStream(stream, null, decodeOpts)
        } ?: return null

        val exifOrientation = try {
            resolver.openInputStream(uri)?.use { stream ->
                ExifInterface(stream).getAttributeInt(
                    ExifInterface.TAG_ORIENTATION,
                    ExifInterface.ORIENTATION_NORMAL
                )
            } ?: ExifInterface.ORIENTATION_NORMAL
        } catch (_: Exception) {
            ExifInterface.ORIENTATION_NORMAL
        }

        return applyExifOrientation(decoded, exifOrientation)
    }

    private fun applyExifOrientation(bitmap: Bitmap, orientation: Int): Bitmap {
        val matrix = Matrix()
        when (orientation) {
            ExifInterface.ORIENTATION_ROTATE_90 -> matrix.postRotate(90f)
            ExifInterface.ORIENTATION_ROTATE_180 -> matrix.postRotate(180f)
            ExifInterface.ORIENTATION_ROTATE_270 -> matrix.postRotate(270f)
            ExifInterface.ORIENTATION_FLIP_HORIZONTAL -> matrix.postScale(-1f, 1f)
            ExifInterface.ORIENTATION_FLIP_VERTICAL -> matrix.postScale(1f, -1f)
            ExifInterface.ORIENTATION_TRANSPOSE -> {
                matrix.postRotate(90f)
                matrix.postScale(-1f, 1f)
            }
            ExifInterface.ORIENTATION_TRANSVERSE -> {
                matrix.postRotate(-90f)
                matrix.postScale(-1f, 1f)
            }
            else -> return bitmap
        }
        val rotated = try {
            Bitmap.createBitmap(bitmap, 0, 0, bitmap.width, bitmap.height, matrix, true)
        } catch (_: Exception) {
            return bitmap
        }
        if (rotated !== bitmap) {
            bitmap.recycle()
        }
        return rotated
    }
}
