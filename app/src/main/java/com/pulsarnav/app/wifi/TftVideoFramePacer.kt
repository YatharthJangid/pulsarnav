package com.pulsarnav.app.wifi

/**
 * Pure-Kotlin jitter-tolerant PTS grid pacer and per-FPS JPEG quality regulator
 * for custom TFT video playback (zero Android dependencies for JVM unit testing).
 *
 * Allows a small early tolerance (`4 ms`) so 29.97/30 fps (`33,367 µs`) and 24 fps
 * (`41,667 µs`) containers with minor timestamp jitter never double-drop frames.
 */
class TftVideoFramePacer(
    private val earlyToleranceUs: Long = DEFAULT_EARLY_TOLERANCE_US
) {

    companion object {
        const val DEFAULT_EARLY_TOLERANCE_US = 4_000L
        const val MIN_VIDEO_JPEG_QUALITY = 25
        const val MAX_VIDEO_JPEG_QUALITY = 88

        /** Scales late-frame drop threshold to the selected FPS interval (floor `25 ms`). */
        fun lateDropThresholdUs(fpsPreset: TftMediaFpsPreset): Long =
            maxOf(25_000L, fpsPreset.frameIntervalUs)

        /**
         * Steers JPEG quality toward [targetJpegBytes] for the next video frame without
         * forcing a second compression pass on frames already below `UDP_MAX_JPEG_BYTES`.
         */
        fun adjustQualityForTargetBytes(
            currentQuality: Int,
            encodedByteSize: Int,
            targetJpegBytes: Int
        ): Int {
            val q = currentQuality.coerceIn(MIN_VIDEO_JPEG_QUALITY, MAX_VIDEO_JPEG_QUALITY)
            val lowWatermark = (targetJpegBytes * 0.80f).toInt()
            val next = when {
                encodedByteSize > targetJpegBytes -> q - 3
                encodedByteSize < lowWatermark -> q + 2
                else -> q
            }
            return next.coerceIn(MIN_VIDEO_JPEG_QUALITY, MAX_VIDEO_JPEG_QUALITY)
        }
    }

    var nextTargetPtsUs: Long = Long.MIN_VALUE
        private set

    fun reset() {
        nextTargetPtsUs = Long.MIN_VALUE
    }

    /**
     * Returns `true` if a decoded frame at [ptsUs] falls on or after the next target grid slot
     * (within [earlyToleranceUs]), advancing [nextTargetPtsUs] by multiples of
     * [TftMediaFpsPreset.frameIntervalUs] to stay drift-free without double-dropping.
     */
    fun shouldSelectFrame(
        ptsUs: Long,
        fpsPreset: TftMediaFpsPreset,
        forced: Boolean = false
    ): Boolean {
        val interval = fpsPreset.frameIntervalUs.coerceAtLeast(1_000L)
        if (nextTargetPtsUs == Long.MIN_VALUE) {
            nextTargetPtsUs = ptsUs + interval
            return true
        }
        if (forced) {
            advancePast(ptsUs, interval)
            return true
        }
        if (ptsUs < nextTargetPtsUs - earlyToleranceUs) {
            return false
        }
        advancePast(ptsUs, interval)
        return true
    }

    private fun advancePast(ptsUs: Long, interval: Long) {
        val threshold = ptsUs + earlyToleranceUs
        if (nextTargetPtsUs <= threshold) {
            val behind = threshold - nextTargetPtsUs
            val steps = (behind / interval) + 1L
            nextTargetPtsUs += steps * interval
        }
    }
}
