package com.pulsarnav.app.wifi

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import java.io.ByteArrayOutputStream
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Zero-bloat looping video producer (MP4 and best-effort MKV/WebM) implementing [TftFrameProducer]
 * using Android platform [MediaExtractor] + [MediaCodec] (`minSdk 26`, no external dependencies).
 *
 * Selects only the first video track (ignoring audio/subtitle tracks so MKV containers with
 * unsupported AC3/DTS/FLAC audio or ASS subtitles still decode when the video codec is supported).
 * Decodes directly to `COLOR_FormatYUV420Flexible` and samples only the visible safe-viewport
 * pixels via [TftYuvViewportSampler] with zero intermediate full-resolution Bitmap allocation.
 */
class TftCustomVideoProducer(
    private val context: Context
) : TftFrameProducer {

    companion object {
        private const val TAG = "TftCustomVideo"
        const val MIN_FRAME_INTERVAL_MS = 67L // Legacy 15 FPS default reference
        private const val STARVATION_GUARD_MS = 250L
        private const val TELEMETRY_INTERVAL_MS = 2_000L
        private const val MAX_INPUT_PUMP_PER_ITER = 4
        const val STATIC_KEEPALIVE_INTERVAL_MS = 600L
        private const val INITIAL_JPEG_QUALITY = 65
        private const val DEQUEUE_INPUT_TIMEOUT_US = 0L
        private const val DEQUEUE_OUTPUT_TIMEOUT_US = 2_000L
        private const val MAX_EMPTY_EOS_LOOPS = 2
    }

    private val lifecycleLock = Any()
    private val bitmapLock = Any()

    private var workerThread: Thread? = null

    @Volatile
    private var running = false
    @Volatile
    private var reloadRequested = false
    @Volatile
    private var currentConfig: TftMediaViewportConfig? = null
    @Volatile
    private var frameCallback: ((ByteArray, Int, Int) -> Unit)? = null
    @Volatile
    private var errorCallback: ((String) -> Unit)? = null
    @Volatile
    private var lastEncoded: TftEncodedJpeg? = null
    @Volatile
    private var forceNextFrameEncode = false

    private val streamingPaused = AtomicBoolean(false)

    private var targetBitmap: Bitmap? = null
    private var targetCanvas: Canvas? = null
    private var pixelBuffer: IntArray? = null
    private val yuvScratch = YuvScratchBuffers()
    private val jpegBuffer = ByteArrayOutputStream(32_768)
    private var lastSampleMs = 0f
    private var lastJpegMs = 0f

    override fun start(
        config: TftMediaViewportConfig,
        onEncodedFrame: (jpeg: ByteArray, quality: Int, byteSize: Int) -> Unit,
        onError: (String) -> Unit
    ) {
        synchronized(lifecycleLock) {
            stopInternalLocked()
            running = true
            reloadRequested = false
            streamingPaused.set(false)
            currentConfig = config
            frameCallback = onEncodedFrame
            errorCallback = onError
            forceNextFrameEncode = true

            val thread = Thread({ runDecodeSupervisor() }, "TftCustomVideoThread").apply {
                isDaemon = true
                start()
            }
            workerThread = thread
            Log.i(TAG, "Started custom video producer (preset=${config.viewportPreset}, scale=${config.scaleMode})")
        }
    }

    override fun updateConfig(config: TftMediaViewportConfig) {
        val prev = currentConfig
        currentConfig = config
        val uriChanged = prev?.mediaUri?.trim().orEmpty() != config.mediaUri?.trim().orEmpty()
        if (uriChanged) {
            reloadRequested = true
            lastEncoded = null
            workerThread?.interrupt()
        } else {
            // Viewport or scale change takes effect on the very next frame (and immediately for error card).
            forceNextFrameEncode = true
        }
    }

    override fun refreshNow() {
        forceNextFrameEncode = true
        if (streamingPaused.get()) return
        val cached = lastEncoded ?: return
        frameCallback?.invoke(cached.bytes, cached.quality, cached.byteSize)
    }

    override fun setStreamingPaused(paused: Boolean) {
        val prev = streamingPaused.getAndSet(paused)
        if (prev && !paused) {
            forceNextFrameEncode = true
            refreshNow()
        }
    }

    override fun stop() {
        synchronized(lifecycleLock) {
            stopInternalLocked()
        }
    }

    private fun stopInternalLocked() {
        running = false
        reloadRequested = false
        val oldThread = workerThread
        workerThread = null
        try {
            oldThread?.interrupt()
        } catch (_: Exception) {}

        if (oldThread != null &&
            Thread.currentThread() !== oldThread &&
            Looper.myLooper() != Looper.getMainLooper()
        ) {
            try {
                oldThread.join(250L)
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
            }
        }

        frameCallback = null
        errorCallback = null
        lastEncoded = null
        synchronized(bitmapLock) {
            targetCanvas = null
            pixelBuffer = null
            try {
                targetBitmap?.recycle()
            } catch (_: Exception) {}
            targetBitmap = null
        }
    }

    private fun runDecodeSupervisor() {
        try {
            while (running) {
                if (reloadRequested) {
                    // Consume wake-up interrupt triggered by updateConfig() when switching video URIs.
                    Thread.interrupted()
                    reloadRequested = false
                } else if (Thread.currentThread().isInterrupted) {
                    break
                }
                val config = currentConfig ?: break
                val uriStr = config.mediaUri?.trim().orEmpty()

                if (uriStr.isEmpty()) {
                    runPlaceholderKeepalive(
                        config = config,
                        title = "NO VIDEO",
                        subtitle = "Pick MP4/MKV in Config",
                        message = "No video selected. Tap Config -> Pick Photo / Video."
                    )
                    continue
                }

                val uri = try {
                    Uri.parse(uriStr)
                } catch (_: Exception) {
                    null
                }
                if (uri == null) {
                    runPlaceholderKeepalive(
                        config = config,
                        title = "MEDIA UNAVAILABLE",
                        subtitle = "Re-pick MP4/MKV in Config",
                        message = "Invalid video URI. Please re-pick the file."
                    )
                    continue
                }

                val outcome = try {
                    decodeAndStreamLoop(uri)
                } catch (t: Throwable) {
                    val detail = "${t.javaClass.simpleName}: ${t.message ?: "unknown error"}"
                    Log.e(TAG, "Unexpected video decoder failure: $detail", t)
                    com.pulsarnav.app.debug.DebugLogRepository.error("TFT_VIDEO", "Video decoder error: $detail")
                    DecodeOutcome.Unsupported("Video decode error ($detail).")
                }
                if (!running || reloadRequested) {
                    continue
                }
                when (outcome) {
                    is DecodeOutcome.Unreadable -> runPlaceholderKeepalive(
                        config = currentConfig ?: config,
                        title = "MEDIA UNAVAILABLE",
                        subtitle = "Re-pick MP4/MKV in Config",
                        message = outcome.reason
                    )
                    is DecodeOutcome.Unsupported -> runPlaceholderKeepalive(
                        config = currentConfig ?: config,
                        title = "VIDEO UNSUPPORTED",
                        subtitle = "Try H.264/HEVC/VP9 MP4",
                        message = outcome.reason
                    )
                    DecodeOutcome.Stopped -> break
                }
            }
        } catch (t: Throwable) {
            val detail = "${t.javaClass.simpleName}: ${t.message ?: "unknown error"}"
            Log.e(TAG, "Fatal guard caught on TftCustomVideoThread: $detail", t)
            com.pulsarnav.app.debug.DebugLogRepository.error("TFT_VIDEO", "Video thread fatal guard: $detail")
            try {
                currentConfig?.let {
                    runPlaceholderKeepalive(
                        config = it,
                        title = "VIDEO UNSUPPORTED",
                        subtitle = "Try H.264/HEVC/VP9 MP4",
                        message = "Video playback stopped ($detail)."
                    )
                }
            } catch (_: Throwable) {}
        }
    }

    private sealed class DecodeOutcome {
        object Stopped : DecodeOutcome()
        data class Unreadable(val reason: String) : DecodeOutcome()
        data class Unsupported(val reason: String) : DecodeOutcome()
    }

    private fun decodeAndStreamLoop(uri: Uri): DecodeOutcome {
        val extractor = MediaExtractor()
        var codec: MediaCodec? = null
        try {
            try {
                extractor.setDataSource(context, uri, null)
            } catch (se: SecurityException) {
                Log.w(TAG, "Persisted video URI permission revoked: ${se.message}")
                return DecodeOutcome.Unreadable("Video permission expired. Please re-pick MP4/MKV.")
            } catch (e: Exception) {
                Log.w(TAG, "Failed opening video URI $uri: ${e.message}")
                return DecodeOutcome.Unreadable("Video file unreadable. Please re-pick MP4/MKV.")
            }

            var videoTrackIndex = -1
            var selectedFormat: MediaFormat? = null
            var selectedMime = ""
            for (i in 0 until extractor.trackCount) {
                val fmt = try {
                    extractor.getTrackFormat(i)
                } catch (_: Exception) {
                    continue
                }
                val mime = fmt.getString(MediaFormat.KEY_MIME)?.lowercase().orEmpty()
                if (mime.startsWith("video/")) {
                    videoTrackIndex = i
                    selectedFormat = fmt
                    selectedMime = mime
                    break
                }
            }

            if (videoTrackIndex < 0 || selectedFormat == null) {
                return DecodeOutcome.Unsupported("No supported video track found in this file.")
            }

            val format = selectedFormat
            try {
                extractor.selectTrack(videoTrackIndex)
            } catch (e: Exception) {
                Log.w(TAG, "Failed selecting video track $videoTrackIndex: ${e.message}")
                return DecodeOutcome.Unsupported("Could not select video track in this file.")
            }
            val rotationDegrees = resolveVideoRotation(uri, format)

            val decoder = configureVideoDecoder(selectedMime, format)
                ?: return DecodeOutcome.Unsupported("Codec not supported by device decoder ($selectedMime).")
            codec = decoder

            val codecName = try {
                decoder.name
            } catch (_: Exception) {
                selectedMime
            }
            var srcSizeLabel = try {
                val w = if (format.containsKey(MediaFormat.KEY_WIDTH)) format.getInteger(MediaFormat.KEY_WIDTH) else 0
                val h = if (format.containsKey(MediaFormat.KEY_HEIGHT)) format.getInteger(MediaFormat.KEY_HEIGHT) else 0
                if (w > 0 && h > 0) "${w}x${h}" else "unknown"
            } catch (_: Exception) {
                "unknown"
            }

            Log.i(TAG, "Decoding video track $videoTrackIndex ($codecName / $selectedMime, src=$srcSizeLabel, rot=$rotationDegrees°)")

            val bufferInfo = MediaCodec.BufferInfo()
            val framePacer = TftVideoFramePacer()
            var inputEos = false
            var outputEos = false
            var currentQuality = INITIAL_JPEG_QUALITY
            var firstPtsUs = Long.MIN_VALUE
            var playbackStartNs = 0L
            var lastEmittedWallMs = 0L
            var lastActiveFpsPreset = currentConfig?.fpsPreset ?: TftMediaFpsPreset.FPS_15
            var framesDecodedInPass = 0
            var consecutiveEmptyEos = 0

            // Per-window telemetry (logged ~every 2s).
            var statsWindowStartMs = SystemClock.elapsedRealtime()
            var statsEncoded = 0
            var statsSkippedFps = 0
            var statsDroppedLate = 0
            var statsSampleMsSum = 0f
            var statsJpegMsSum = 0f
            var statsBytesSum = 0L

            while (running && !reloadRequested && !Thread.currentThread().isInterrupted) {
                if (streamingPaused.get()) {
                    // Hold position while the cluster pauses mirroring; re-anchor on resume.
                    firstPtsUs = Long.MIN_VALUE
                    playbackStartNs = 0L
                    framePacer.reset()
                    statsWindowStartMs = SystemClock.elapsedRealtime()
                    statsEncoded = 0
                    statsSkippedFps = 0
                    statsDroppedLate = 0
                    statsSampleMsSum = 0f
                    statsJpegMsSum = 0f
                    statsBytesSum = 0L
                    if (!sleepInterruptibly(50L)) break
                    continue
                }

                // Pick up live FPS preset changes without reopening MediaExtractor/MediaCodec.
                val loopFpsPreset = currentConfig?.fpsPreset ?: TftMediaFpsPreset.FPS_15
                if (loopFpsPreset != lastActiveFpsPreset) {
                    lastActiveFpsPreset = loopFpsPreset
                    framePacer.reset()
                    forceNextFrameEncode = true
                }

                // Pump up to MAX_INPUT_PUMP_PER_ITER input buffers with 0 timeout so feeding never stalls behind output waits.
                if (!inputEos) {
                    var pumped = 0
                    while (pumped < MAX_INPUT_PUMP_PER_ITER && !inputEos && running && !reloadRequested) {
                        val inputIndex = try {
                            decoder.dequeueInputBuffer(DEQUEUE_INPUT_TIMEOUT_US)
                        } catch (e: Exception) {
                            Log.w(TAG, "dequeueInputBuffer failed: ${e.message}")
                            return DecodeOutcome.Unsupported("Decoder failed while reading video stream.")
                        }
                        if (inputIndex < 0) break
                        pumped++

                        val inputBuffer = try {
                            decoder.getInputBuffer(inputIndex)
                        } catch (_: Exception) {
                            null
                        }
                        if (inputBuffer == null) {
                            break
                        }
                        inputBuffer.clear()
                        val sampleSize = try {
                            extractor.readSampleData(inputBuffer, 0)
                        } catch (iae: IllegalArgumentException) {
                            // Oversized keyframe exceeds codec input buffer capacity on high-bitrate clips.
                            Log.w(TAG, "Video sample exceeds codec input buffer: ${iae.message}")
                            return DecodeOutcome.Unsupported("Video bitrate/resolution exceeds device decoder buffer.")
                        } catch (e: Exception) {
                            Log.w(TAG, "readSampleData failed: ${e.message}")
                            return DecodeOutcome.Unsupported("Failed reading video sample data.")
                        }
                        if (sampleSize < 0) {
                            try {
                                decoder.queueInputBuffer(
                                    inputIndex,
                                    0,
                                    0,
                                    0L,
                                    MediaCodec.BUFFER_FLAG_END_OF_STREAM
                                )
                            } catch (e: Exception) {
                                Log.w(TAG, "queueInputBuffer EOS failed: ${e.message}")
                                return DecodeOutcome.Unsupported("Decoder rejected end-of-stream marker.")
                            }
                            inputEos = true
                        } else {
                            val ptsUs = try {
                                extractor.sampleTime.coerceAtLeast(0L)
                            } catch (_: Exception) {
                                0L
                            }
                            try {
                                decoder.queueInputBuffer(inputIndex, 0, sampleSize, ptsUs, 0)
                                extractor.advance()
                            } catch (e: Exception) {
                                Log.w(TAG, "queueInputBuffer/advance failed: ${e.message}")
                                return DecodeOutcome.Unsupported("Decoder rejected video frame data.")
                            }
                        }
                    }
                }

                if (!outputEos) {
                    val outputIndex = try {
                        decoder.dequeueOutputBuffer(bufferInfo, DEQUEUE_OUTPUT_TIMEOUT_US)
                    } catch (e: Exception) {
                        Log.w(TAG, "dequeueOutputBuffer failed: ${e.message}")
                        return DecodeOutcome.Unsupported("Decoder failed while decoding video frame.")
                    }
                    when {
                        outputIndex >= 0 -> {
                            val isEos = (bufferInfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0
                            val hasContent = bufferInfo.size > 0 && !isEos
                            var image: android.media.Image? = null
                            try {
                                if (hasContent) {
                                    framesDecodedInPass++
                                    val ptsUs = bufferInfo.presentationTimeUs.coerceAtLeast(0L)
                                    val forced = forceNextFrameEncode

                                    if (firstPtsUs == Long.MIN_VALUE) {
                                        firstPtsUs = ptsUs
                                        playbackStartNs = SystemClock.elapsedRealtimeNanos()
                                    }

                                    val activePreset = currentConfig?.fpsPreset ?: lastActiveFpsPreset
                                    if (activePreset != lastActiveFpsPreset) {
                                        lastActiveFpsPreset = activePreset
                                        framePacer.reset()
                                    }

                                    val elapsedUs = (SystemClock.elapsedRealtimeNanos() - playbackStartNs) / 1000L
                                    val videoTimeUs = ptsUs - firstPtsUs
                                    val lateDropUs = TftVideoFramePacer.lateDropThresholdUs(activePreset)

                                    val selectedByFpsGrid = framePacer.shouldSelectFrame(
                                        ptsUs = ptsUs,
                                        fpsPreset = activePreset,
                                        forced = forced
                                    )

                                    val nowWallMs = SystemClock.elapsedRealtime()
                                    val dropAsLate = !forced &&
                                        videoTimeUs < elapsedUs - lateDropUs &&
                                        lastEmittedWallMs > 0L &&
                                        (nowWallMs - lastEmittedWallMs) < STARVATION_GUARD_MS

                                    if (!selectedByFpsGrid) {
                                        statsSkippedFps++
                                    } else if (dropAsLate) {
                                        statsDroppedLate++
                                    } else {
                                        if (!forced && videoTimeUs > elapsedUs + 3_000L) {
                                            if (!waitUntilNanos(playbackStartNs + (videoTimeUs * 1000L))) {
                                                break
                                            }
                                        }

                                        if (!streamingPaused.get()) {
                                            image = try {
                                                decoder.getOutputImage(outputIndex)
                                            } catch (_: Exception) {
                                                null
                                            }
                                            val img = image
                                            val activeCfg = currentConfig
                                            if (img != null && activeCfg != null) {
                                                val cr = img.cropRect
                                                if (cr.width() > 0 && cr.height() > 0) {
                                                    srcSizeLabel = "${cr.width()}x${cr.height()}"
                                                } else if (img.width > 0 && img.height > 0) {
                                                    srcSizeLabel = "${img.width}x${img.height}"
                                                }
                                                val encoded = try {
                                                    sampleAndEncodeFrame(img, rotationDegrees, activeCfg, currentQuality)
                                                } catch (t: Throwable) {
                                                    Log.w(TAG, "Skipped bad video frame: ${t.javaClass.simpleName}: ${t.message}")
                                                    null
                                                }
                                                if (encoded != null) {
                                                    forceNextFrameEncode = false
                                                    lastEncoded = encoded
                                                    lastEmittedWallMs = SystemClock.elapsedRealtime()
                                                    statsEncoded++
                                                    statsSampleMsSum += lastSampleMs
                                                    statsJpegMsSum += lastJpegMs
                                                    statsBytesSum += encoded.byteSize
                                                    currentQuality = TftVideoFramePacer.adjustQualityForTargetBytes(
                                                        currentQuality = encoded.quality,
                                                        encodedByteSize = encoded.byteSize,
                                                        targetJpegBytes = activeCfg.fpsPreset.targetJpegBytes
                                                    )
                                                    frameCallback?.invoke(encoded.bytes, encoded.quality, encoded.byteSize)
                                                }
                                            }
                                        }
                                    }
                                }
                            } finally {
                                try {
                                    image?.close()
                                } catch (_: Exception) {}
                                try {
                                    decoder.releaseOutputBuffer(outputIndex, false)
                                } catch (_: Exception) {}
                            }

                            if (isEos) {
                                outputEos = true
                            }
                        }
                        outputIndex == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                            try {
                                val outFmt = decoder.outputFormat
                                Log.d(TAG, "Video output format changed: $outFmt")
                            } catch (_: Exception) {}
                        }
                        else -> Unit
                    }
                }

                // Emit concise video performance telemetry roughly every 2 seconds.
                val nowStatsMs = SystemClock.elapsedRealtime()
                val windowMs = nowStatsMs - statsWindowStartMs
                if (windowMs >= TELEMETRY_INTERVAL_MS) {
                    val encodedFps = if (windowMs > 0L) (statsEncoded * 1000f) / windowMs.toFloat() else 0f
                    val avgSampleMs = if (statsEncoded > 0) statsSampleMsSum / statsEncoded else 0f
                    val avgJpegMs = if (statsEncoded > 0) statsJpegMsSum / statsEncoded else 0f
                    val avgBytes = if (statsEncoded > 0) statsBytesSum / statsEncoded else 0L
                    val telemetryFps = currentConfig?.fpsPreset?.fps ?: lastActiveFpsPreset.fps
                    com.pulsarnav.app.debug.DebugLogRepository.wifi(
                        "TFT_VIDEO",
                        String.format(
                            java.util.Locale.US,
                            "codec=%s src=%s targetFps=%d avgBytes=%d sampleMs=%.2f jpegMs=%.2f encodedFps=%.1f skippedFpsCap=%d droppedLate=%d",
                            codecName,
                            srcSizeLabel,
                            telemetryFps,
                            avgBytes,
                            avgSampleMs,
                            avgJpegMs,
                            encodedFps,
                            statsSkippedFps,
                            statsDroppedLate
                        )
                    )
                    statsWindowStartMs = nowStatsMs
                    statsEncoded = 0
                    statsSkippedFps = 0
                    statsDroppedLate = 0
                    statsSampleMsSum = 0f
                    statsJpegMsSum = 0f
                    statsBytesSum = 0L
                }

                if (outputEos) {
                    if (framesDecodedInPass == 0) {
                        consecutiveEmptyEos++
                        if (consecutiveEmptyEos >= MAX_EMPTY_EOS_LOOPS) {
                            return DecodeOutcome.Unsupported("Video stream produced no decodable frames.")
                        }
                    } else {
                        consecutiveEmptyEos = 0
                    }
                    // Seamless loop to start of video stream.
                    try {
                        extractor.seekTo(0L, MediaExtractor.SEEK_TO_PREVIOUS_SYNC)
                        decoder.flush()
                    } catch (e: Exception) {
                        Log.w(TAG, "Loop seek failed: ${e.message}")
                        return DecodeOutcome.Unsupported("Failed looping video stream.")
                    }
                    inputEos = false
                    outputEos = false
                    firstPtsUs = Long.MIN_VALUE
                    playbackStartNs = 0L
                    framePacer.reset()
                    framesDecodedInPass = 0
                }
            }
            return DecodeOutcome.Stopped
        } finally {
            try {
                codec?.stop()
            } catch (_: Exception) {}
            try {
                codec?.release()
            } catch (_: Exception) {}
            try {
                extractor.release()
            } catch (_: Exception) {}
        }
    }

    private fun configureVideoDecoder(mime: String, format: MediaFormat): MediaCodec? {
        // Attempt 1: request flexible YUV420 explicitly.
        var attempt1: MediaCodec? = null
        val firstTry = try {
            format.setInteger(
                MediaFormat.KEY_COLOR_FORMAT,
                MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Flexible
            )
            val created = MediaCodec.createDecoderByType(mime)
            attempt1 = created
            created.configure(format, null, null, 0)
            created.start()
            created
        } catch (e: Exception) {
            try { attempt1?.release() } catch (_: Exception) {}
            Log.w(TAG, "Decoder configure with COLOR_FormatYUV420Flexible failed ($mime): ${e.message}; retrying default format")
            null
        }
        if (firstTry != null) return firstTry

        // Attempt 2: let Pixel/Exynos/QCOM decoder choose its native YUV layout without KEY_COLOR_FORMAT override.
        var fallback: MediaCodec? = null
        return try {
            val cleanFormat = MediaFormat.createVideoFormat(
                mime,
                if (format.containsKey(MediaFormat.KEY_WIDTH)) format.getInteger(MediaFormat.KEY_WIDTH) else TftWifiProtocol.TFT_WIDTH,
                if (format.containsKey(MediaFormat.KEY_HEIGHT)) format.getInteger(MediaFormat.KEY_HEIGHT) else TftWifiProtocol.TFT_HEIGHT
            )
            for (csdKey in listOf("csd-0", "csd-1", "csd-2")) {
                if (format.containsKey(csdKey)) {
                    format.getByteBuffer(csdKey)?.let { buf -> cleanFormat.setByteBuffer(csdKey, buf) }
                }
            }
            val created = MediaCodec.createDecoderByType(mime)
            fallback = created
            created.configure(cleanFormat, null, null, 0)
            created.start()
            created
        } catch (e: Exception) {
            try { fallback?.release() } catch (_: Exception) {}
            Log.w(TAG, "Fallback decoder configure failed ($mime): ${e.message}")
            null
        }
    }

    private fun resolveVideoRotation(uri: Uri, format: MediaFormat): Int {
        if (format.containsKey(MediaFormat.KEY_ROTATION)) {
            return try {
                TftYuvViewportSampler.normalizeRotationDegrees(format.getInteger(MediaFormat.KEY_ROTATION))
            } catch (_: Exception) {
                0
            }
        }
        val retriever = MediaMetadataRetriever()
        return try {
            retriever.setDataSource(context, uri)
            val raw = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION)
            TftYuvViewportSampler.normalizeRotationDegrees(raw?.toIntOrNull() ?: 0)
        } catch (_: Exception) {
            0
        } finally {
            try {
                retriever.release()
            } catch (_: Exception) {}
        }
    }

    private fun sampleAndEncodeFrame(
        image: android.media.Image,
        rotationDegrees: Int,
        config: TftMediaViewportConfig,
        quality: Int
    ): TftEncodedJpeg? {
        val imgPlanes = image.planes
        if (imgPlanes.size < 3) return null

        val cr = image.cropRect
        val cropRect = if (cr.width() > 0 && cr.height() > 0) {
            IntRect(cr.left, cr.top, cr.right, cr.bottom)
        } else {
            IntRect(0, 0, image.width, image.height)
        }

        val framePlanes = YuvFramePlanes(
            y = YuvPlaneData(imgPlanes[0].buffer, imgPlanes[0].rowStride, imgPlanes[0].pixelStride),
            u = YuvPlaneData(imgPlanes[1].buffer, imgPlanes[1].rowStride, imgPlanes[1].pixelStride),
            v = YuvPlaneData(imgPlanes[2].buffer, imgPlanes[2].rowStride, imgPlanes[2].pixelStride),
            width = image.width,
            height = image.height,
            cropRect = cropRect
        )

        return synchronized(bitmapLock) {
            if (!running) return@synchronized null
            val dstBmp = ensureTargetBitmap()
            if (dstBmp.isRecycled || !dstBmp.isMutable) return@synchronized null
            val pixels = ensurePixelBuffer()
            val sampleStartNs = SystemClock.elapsedRealtimeNanos()
            TftYuvViewportSampler.sampleIntoPixels(
                planes = framePlanes,
                rotationDegrees = rotationDegrees,
                viewport = config.viewportPreset.rect,
                scaleMode = config.scaleMode,
                outPixels = pixels,
                canvasW = TftWifiProtocol.TFT_WIDTH,
                canvasH = TftWifiProtocol.TFT_HEIGHT,
                scratch = yuvScratch
            )
            dstBmp.setPixels(
                pixels,
                0,
                TftWifiProtocol.TFT_WIDTH,
                0,
                0,
                TftWifiProtocol.TFT_WIDTH,
                TftWifiProtocol.TFT_HEIGHT
            )
            val jpegStartNs = SystemClock.elapsedRealtimeNanos()
            val encoded = TftMediaFrameComposer.encodeAdaptiveJpeg(
                bitmap = dstBmp,
                initialQuality = quality,
                outputBuffer = jpegBuffer,
                allowStepUp = false,
                singlePassIfUnderMax = true
            )
            val doneNs = SystemClock.elapsedRealtimeNanos()
            lastSampleMs = (jpegStartNs - sampleStartNs) / 1_000_000f
            lastJpegMs = (doneNs - jpegStartNs) / 1_000_000f
            encoded
        }
    }

    private fun runPlaceholderKeepalive(
        config: TftMediaViewportConfig,
        title: String,
        subtitle: String,
        message: String
    ) {
        errorCallback?.invoke(message)
        var renderedPreset = config.viewportPreset
        var placeholder = encodePlaceholderSafely(renderedPreset, title, subtitle)
        lastEncoded = placeholder

        while (running && !reloadRequested && !Thread.currentThread().isInterrupted) {
            val activePreset = currentConfig?.viewportPreset ?: renderedPreset
            if (activePreset != renderedPreset) {
                renderedPreset = activePreset
                placeholder = encodePlaceholderSafely(renderedPreset, title, subtitle)
                lastEncoded = placeholder
            }
            if (!streamingPaused.get() && placeholder != null) {
                frameCallback?.invoke(placeholder.bytes, placeholder.quality, placeholder.byteSize)
            }
            if (!sleepInterruptibly(STATIC_KEEPALIVE_INTERVAL_MS)) break
        }
    }

    private fun encodePlaceholderSafely(
        preset: TftMediaViewportPreset,
        title: String,
        subtitle: String
    ): TftEncodedJpeg? {
        return synchronized(bitmapLock) {
            if (!running) return@synchronized null
            val dstBmp = ensureTargetBitmap()
            val dstCanvas = targetCanvas ?: Canvas(dstBmp).also { targetCanvas = it }
            TftMediaFrameComposer.drawPlaceholderCard(dstCanvas, preset, title, subtitle)
            TftMediaFrameComposer.encodeAdaptiveJpeg(
                bitmap = dstBmp,
                initialQuality = 75,
                outputBuffer = jpegBuffer,
                allowStepUp = true
            )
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

    private fun ensurePixelBuffer(): IntArray {
        val needed = TftWifiProtocol.TFT_WIDTH * TftWifiProtocol.TFT_HEIGHT
        return pixelBuffer?.takeIf { it.size == needed }
            ?: IntArray(needed).also { pixelBuffer = it }
    }

    private fun waitUntilNanos(targetWallNanos: Long): Boolean {
        while (running && !reloadRequested && !streamingPaused.get() && !Thread.currentThread().isInterrupted) {
            val remainingMs = (targetWallNanos - SystemClock.elapsedRealtimeNanos()) / 1_000_000L
            if (remainingMs <= 1L) return true
            if (!sleepInterruptibly(remainingMs.coerceAtMost(25L))) return false
        }
        return running && !reloadRequested && !Thread.currentThread().isInterrupted
    }

    private fun sleepInterruptibly(ms: Long): Boolean {
        return try {
            Thread.sleep(ms.coerceAtLeast(1L))
            running && !reloadRequested
        } catch (_: InterruptedException) {
            if (!reloadRequested) {
                Thread.currentThread().interrupt()
            }
            false
        }
    }
}
