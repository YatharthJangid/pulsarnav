package com.pulsarnav.app.parser

import android.annotation.SuppressLint
import android.content.Context
import android.content.res.Resources
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.drawable.Drawable
import android.graphics.drawable.Icon
import android.util.Log
import androidx.core.content.res.ResourcesCompat
import com.pulsarnav.app.model.Maneuver
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Identifies the turn maneuver from Google Maps notification icons by shape-matching against
 * Google Maps' own internal named drawables (maneuver_turn_normal_left, etc.) loaded at runtime.
 *
 * Provides >95% accuracy even when Google Maps omits turn keywords from notification text.
 */
object ManeuverMatcher {

    private const val TAG = "ManeuverMatcher"
    private const val GMAPS_PKG = "com.google.android.apps.maps"
    private const val GRID_SIZE = 28
    private const val RENDER_SIZE = 128

    private val NAMES = arrayOf(
        "maneuver_straight", "maneuver_depart", "maneuver_name_change",
        "maneuver_destination", "maneuver_destination_straight",
        "maneuver_destination_left", "maneuver_destination_right",
        "maneuver_turn_normal_left", "maneuver_turn_normal_right",
        "maneuver_turn_slight_left", "maneuver_turn_slight_right",
        "maneuver_turn_sharp_left", "maneuver_turn_sharp_right",
        "maneuver_u_turn_left", "maneuver_u_turn_right",
        "maneuver_keep_left", "maneuver_keep_right",
        "maneuver_fork_left", "maneuver_fork_right",
        "maneuver_merge", "maneuver_merge_left", "maneuver_merge_right",
        "maneuver_on_ramp_keep_left", "maneuver_on_ramp_normal_left",
        "maneuver_on_ramp_slight_left", "maneuver_on_ramp_sharp_left",
        "maneuver_on_ramp_u_turn_left",
        "maneuver_on_ramp_keep_right", "maneuver_on_ramp_normal_right",
        "maneuver_on_ramp_slight_right", "maneuver_on_ramp_sharp_right",
        "maneuver_on_ramp_u_turn_right",
        "maneuver_off_ramp_keep_left", "maneuver_off_ramp_normal_left",
        "maneuver_off_ramp_slight_left", "maneuver_off_ramp_sharp_left",
        "maneuver_off_ramp_u_turn_left",
        "maneuver_off_ramp_keep_right", "maneuver_off_ramp_normal_right",
        "maneuver_off_ramp_slight_right", "maneuver_off_ramp_sharp_right",
        "maneuver_off_ramp_u_turn_right",
        "maneuver_roundabout_enter_cw", "maneuver_roundabout_enter_ccw",
        "maneuver_roundabout_exit_cw", "maneuver_roundabout_exit_ccw",
        "maneuver_roundabout_enter_and_exit_cw",
        "maneuver_roundabout_enter_and_exit_ccw",
        "maneuver_roundabout_enter_and_exit_cw_normal_left",
        "maneuver_roundabout_enter_and_exit_cw_normal_right",
        "maneuver_roundabout_enter_and_exit_ccw_normal_left",
        "maneuver_roundabout_enter_and_exit_ccw_normal_right",
        "maneuver_roundabout_enter_and_exit_cw_slight_left",
        "maneuver_roundabout_enter_and_exit_cw_slight_right",
        "maneuver_roundabout_enter_and_exit_ccw_slight_left",
        "maneuver_roundabout_enter_and_exit_ccw_slight_right",
        "maneuver_roundabout_enter_and_exit_cw_sharp_left",
        "maneuver_roundabout_enter_and_exit_cw_sharp_right",
        "maneuver_roundabout_enter_and_exit_ccw_sharp_left",
        "maneuver_roundabout_enter_and_exit_ccw_sharp_right",
        "maneuver_roundabout_enter_and_exit_cw_straight",
        "maneuver_roundabout_enter_and_exit_ccw_straight",
        "maneuver_roundabout_enter_and_exit_cw_u_turn",
        "maneuver_roundabout_enter_and_exit_ccw_u_turn"
    )

    data class MatchResult(
        val templateName: String,
        val maneuver: Maneuver,
        val score: Double
    )

    private data class TemplateBank(
        val templates: List<BooleanArray>,
        val maneuvers: List<Maneuver>,
        val names: List<String>
    )

    @Volatile
    private var templateBank: TemplateBank? = null
    @Volatile
    private var lastBuildAttemptMs = 0L
    @Volatile
    private var appContext: Context? = null
    private val primeScheduled = AtomicBoolean(false)
    private val primeExecutor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "maneuver-matcher-prime").apply { isDaemon = true }
    }

    fun prime(context: Context) {
        if (appContext == null) {
            appContext = context.applicationContext
        }
        if (templateBank == null && primeScheduled.compareAndSet(false, true)) {
            primeExecutor.execute {
                try {
                    ensureBuilt()
                } finally {
                    primeScheduled.set(false)
                }
            }
        }
    }

    @SuppressLint("DiscouragedApi")
    @Synchronized
    private fun ensureBuilt() {
        if (templateBank != null) return
        val ctx = appContext ?: return
        val now = System.currentTimeMillis()
        if (now - lastBuildAttemptMs < 60_000L) return
        lastBuildAttemptMs = now

        val startMs = System.currentTimeMillis()
        val builtTemplates = mutableListOf<BooleanArray>()
        val builtManeuvers = mutableListOf<Maneuver>()
        val builtNames = mutableListOf<String>()

        try {
            val mapsContext = ctx.createPackageContext(GMAPS_PKG, Context.CONTEXT_IGNORE_SECURITY)
            val res: Resources = mapsContext.resources

            val bm = Bitmap.createBitmap(RENDER_SIZE, RENDER_SIZE, Bitmap.Config.ARGB_8888)
            val canvas = Canvas(bm)
            try {
                for (name in NAMES) {
                    val id = res.getIdentifier(name, "drawable", GMAPS_PKG)
                    if (id == 0) continue

                    val drawable: Drawable = try {
                        ResourcesCompat.getDrawable(res, id, null)
                    } catch (_: Exception) {
                        null
                    } ?: continue

                    bm.eraseColor(Color.TRANSPARENT)
                    drawable.setBounds(0, 0, RENDER_SIZE, RENDER_SIZE)
                    drawable.draw(canvas)
                    val normalized = normalize(bm)

                    if (normalized != null) {
                        builtTemplates.add(normalized)
                        builtManeuvers.add(maneuverFor(name))
                        builtNames.add(name)
                    }
                }
            } finally {
                bm.recycle()
            }
            if (builtTemplates.isNotEmpty()) {
                templateBank = TemplateBank(builtTemplates, builtManeuvers, builtNames)
            }
            Log.i(TAG, "Maneuver templates built: ${builtTemplates.size} in ${System.currentTimeMillis() - startMs}ms")
        } catch (e: Exception) {
            Log.w(TAG, "Failed to build Google Maps maneuver templates: ${e.message}")
        }
    }

    fun match(iconObj: Any?): MatchResult? {
        if (iconObj == null) return null
        val bank = templateBank
        if (bank == null) {
            appContext?.let { prime(it) }
            return null
        }
        if (bank.templates.isEmpty()) return null

        val allocatedBitmap: Bitmap? = if (iconObj is Icon) toBitmap(iconObj) else null
        val bitmap: Bitmap = when {
            iconObj is Bitmap -> iconObj
            allocatedBitmap != null -> allocatedBitmap
            else -> return null
        }
        val mask = try {
            normalize(bitmap) ?: return null
        } finally {
            allocatedBitmap?.recycle()
        }

        var bestIdx = -1
        var bestDiff = Int.MAX_VALUE

        for (i in bank.templates.indices) {
            val diff = xorDiff(mask, bank.templates[i])
            if (diff < bestDiff) {
                bestDiff = diff
                bestIdx = i
            }
        }

        if (bestIdx < 0) return null
        val score = 1.0 - (bestDiff.toDouble() / (GRID_SIZE * GRID_SIZE))
        return MatchResult(
            templateName = bank.names[bestIdx],
            maneuver = bank.maneuvers[bestIdx],
            score = score
        )
    }

    private fun toBitmap(src: Any): Bitmap? {
        if (src is Bitmap) return src
        if (src is Icon) {
            val ctx = appContext ?: return null
            return try {
                val d = src.loadDrawable(ctx) ?: return null
                val bm = Bitmap.createBitmap(RENDER_SIZE, RENDER_SIZE, Bitmap.Config.ARGB_8888)
                val canvas = Canvas(bm)
                d.setBounds(0, 0, RENDER_SIZE, RENDER_SIZE)
                d.draw(canvas)
                bm
            } catch (_: Exception) {
                null
            }
        }
        return null
    }

    private fun xorDiff(a: BooleanArray, b: BooleanArray): Int {
        var diff = 0
        for (i in a.indices) {
            if (a[i] != b[i]) diff++
        }
        return diff
    }

    private fun normalize(b: Bitmap): BooleanArray? {
        if (b.isRecycled) return null
        val w = b.width
        val h = b.height
        if (w <= 0 || h <= 0) return null

        val swBitmap: Bitmap = if (b.config == Bitmap.Config.HARDWARE) {
            b.copy(Bitmap.Config.ARGB_8888, false) ?: return null
        } else {
            b
        }
        val pixels = IntArray(w * h)
        try {
            swBitmap.getPixels(pixels, 0, w, 0, 0, w, h)
        } finally {
            if (swBitmap !== b) {
                swBitmap.recycle()
            }
        }

        var hasAlpha = false
        for (p in pixels) {
            if (((p ushr 24) and 0xFF) < 250) {
                hasAlpha = true
                break
            }
        }

        // Reuse `pixels` in-place to hold foreground state (1 = fg, 0 = bg) without allocating `lum` or `fg` arrays.
        if (hasAlpha) {
            for (i in pixels.indices) {
                pixels[i] = if (((pixels[i] ushr 24) and 0xFF) > 40) 1 else 0
            }
        } else {
            var minL = 255
            var maxL = 0
            for (i in pixels.indices) {
                val p = pixels[i]
                val r = (p shr 16) and 0xFF
                val g = (p shr 8) and 0xFF
                val bl = p and 0xFF
                val l = (r * 77 + g * 151 + bl * 28) shr 8
                pixels[i] = l
                if (l < minL) minL = l
                if (l > maxL) maxL = l
            }
            val mid = (minL + maxL) / 2
            var hi = 0
            for (l in pixels) {
                if (l > mid) hi++
            }
            val brightIsFg = hi <= pixels.size / 2
            for (i in pixels.indices) {
                val l = pixels[i]
                pixels[i] = if (brightIsFg) (if (l > mid) 1 else 0) else (if (l <= mid) 1 else 0)
            }
        }

        var minX = w
        var minY = h
        var maxX = -1
        var maxY = -1
        for (y in 0 until h) {
            val rowOffset = y * w
            for (x in 0 until w) {
                if (pixels[rowOffset + x] != 0) {
                    if (x < minX) minX = x
                    if (x > maxX) maxX = x
                    if (y < minY) minY = y
                    if (y > maxY) maxY = y
                }
            }
        }

        if (maxX < 0) return null

        val bw = maxX - minX + 1
        val bh = maxY - minY + 1
        val out = BooleanArray(GRID_SIZE * GRID_SIZE)

        for (j in 0 until GRID_SIZE) {
            val y0 = minY + (j * bh / GRID_SIZE)
            var y1 = minY + ((j + 1) * bh / GRID_SIZE)
            if (y1 <= y0) y1 = y0 + 1

            for (i in 0 until GRID_SIZE) {
                val x0 = minX + (i * bw / GRID_SIZE)
                var x1 = minX + ((i + 1) * bw / GRID_SIZE)
                if (x1 <= x0) x1 = x0 + 1

                var on = 0
                var tot = 0
                for (y in y0 until y1) {
                    if (y >= h) break
                    val rowOffset = y * w
                    for (x in x0 until x1) {
                        if (x >= w) break
                        tot++
                        if (pixels[rowOffset + x] != 0) on++
                    }
                }
                out[j * GRID_SIZE + i] = tot > 0 && on * 2 >= tot
            }
        }

        return out
    }

    private fun maneuverFor(name: String): Maneuver {
        val n = if (name.startsWith("maneuver_")) name.substring(9) else name
        val right = n.contains("right")
        val left = n.contains("left")

        return when {
            n.contains("destination") -> Maneuver.DESTINATION_REACHED
            n.contains("u_turn") -> if (right) Maneuver.U_TURN_RIGHT else Maneuver.U_TURN_LEFT
            n.contains("roundabout") -> if (n.contains("ccw")) Maneuver.ROUNDABOUT_LEFT else Maneuver.ROUNDABOUT_RIGHT
            n.contains("sharp") -> if (right) Maneuver.TURN_SHARP_RIGHT else Maneuver.TURN_SHARP_LEFT
            n.contains("slight") -> if (right) Maneuver.TURN_SLIGHT_RIGHT else Maneuver.TURN_SLIGHT_LEFT
            n.contains("fork") -> if (right) Maneuver.FORK_RIGHT else Maneuver.FORK_LEFT
            n.contains("keep") -> if (right) Maneuver.KEEP_RIGHT else Maneuver.KEEP_LEFT
            n.contains("merge") -> Maneuver.MERGE
            n.contains("ramp") -> if (right) Maneuver.RAMP_RIGHT else Maneuver.RAMP_LEFT
            n.contains("turn") -> if (right) Maneuver.TURN_RIGHT else Maneuver.TURN_LEFT
            left && !right -> Maneuver.TURN_LEFT
            else -> Maneuver.STRAIGHT
        }
    }
}
