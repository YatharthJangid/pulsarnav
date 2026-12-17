package com.pulsarnav.app.wifi

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorMatrix
import android.graphics.ColorMatrixColorFilter
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.Typeface
import android.location.Geocoder
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import android.util.LruCache
import androidx.core.content.ContextCompat
import com.pulsarnav.app.ble.BajajBleManager
import com.pulsarnav.app.data.AppSettings
import com.pulsarnav.app.debug.DebugCategory
import com.pulsarnav.app.debug.DebugLogRepository
import com.pulsarnav.app.model.Maneuver
import com.pulsarnav.app.navigation.NavigationIntentLauncher
import com.pulsarnav.app.parser.ParsedNavigationStep
import com.pulsarnav.app.service.BikeBleForegroundService
import com.pulsarnav.app.service.GoogleMapsNotificationListener
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.net.URLDecoder
import java.net.URLEncoder
import java.time.Instant
import java.time.ZoneId
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt
import kotlin.math.tan

data class GeoPoint(
    val lat: Double,
    val lng: Double
)

data class RouteStepPlan(
    val maneuver: Maneuver,
    val instructionTitle: String,
    val streetName: String,
    val distanceMeters: Double,
    val durationSeconds: Double,
    val startLocation: GeoPoint,
    val cumulativeMetersAtStepStart: Double,
    val cumulativeMetersAtStepEnd: Double,
    val roundaboutExit: Int = 0
)

data class ActiveRoutePlan(
    val destinationLabel: String,
    val destination: GeoPoint,
    val origin: GeoPoint,
    val polyline: List<GeoPoint>,
    val cumulativeMeters: DoubleArray,
    val steps: List<RouteStepPlan>,
    val totalDistanceMeters: Double,
    val totalDurationSeconds: Double,
    val createdAtMs: Long = System.currentTimeMillis(),
    val normMercatorX: DoubleArray = DoubleArray(polyline.size) { i ->
        TftMapMathAndParser.lngToNormX(polyline[i].lng)
    },
    val normMercatorY: DoubleArray = DoubleArray(polyline.size) { i ->
        TftMapMathAndParser.latToNormY(polyline[i].lat)
    },
    val destNormX: Double = TftMapMathAndParser.lngToNormX(destination.lng),
    val destNormY: Double = TftMapMathAndParser.latToNormY(destination.lat)
)

data class PendingRouteTarget(
    val destination: GeoPoint,
    val label: String
)

data class RecentDestination(
    val name: String,
    val lat: Double,
    val lng: Double,
    val timestamp: Long = System.currentTimeMillis()
)

data class ParsedMapTarget(
    val label: String,
    val lat: Double? = null,
    val lng: Double? = null,
    val query: String? = null,
    val urlToResolve: String? = null
)

data class PlaceSuggestion(
    val title: String,
    val subtitle: String,
    val lat: Double,
    val lng: Double,
    val distanceMeters: Double? = null,
    val source: String = "search" // "saved", "recent", "search"
)

data class RouteProgressSnapshot(
    val nextStep: ParsedNavigationStep,
    val activeStepIndex: Int,
    val distanceToNextTurnMeters: Int,
    val remainingTotalMeters: Int,
    val remainingDurationSeconds: Int,
    val offRouteMeters: Double,
    val arrived: Boolean,
    val isRerouteNeeded: Boolean = false
)

data class TftLiveMapUiState(
    val hasGpsFix: Boolean = false,
    val lat: Double = 0.0,
    val lng: Double = 0.0,
    val previewLat: Double? = null,
    val previewLng: Double? = null,
    val bearingDeg: Float = 0f,
    val speedKmh: Float = 0f,
    val zoomLevel: Int = 16,
    val headingUp: Boolean = true,
    val routeActive: Boolean = false,
    val destinationLabel: String = "",
    val remainingDistanceText: String = "",
    val remainingEtaText: String = "",
    val isLoadingRoute: Boolean = false,
    val isRerouting: Boolean = false,
    val statusMessage: String = ""
)

data class ResolvedHeadingUpdate(
    val bearingDeg: Float,
    val speedKmh: Float,
    val hasHeadingLock: Boolean,
    val anchorLat: Double,
    val anchorLng: Double,
    val anchorTimestampMs: Long
)

object TftMapMathAndParser {

    private const val EARTH_RADIUS_M = 6_371_000.0
    private const val ARRIVAL_THRESHOLD_M = 25.0
    const val OFF_ROUTE_REROUTE_THRESHOLD_M = 35.0
    private const val HEADING_ANCHOR_STEP_M = 6.0

    fun resolveHeadingUpdate(
        lat: Double,
        lng: Double,
        timestampMs: Long,
        hasPrevFix: Boolean,
        prevLat: Double,
        prevLng: Double,
        prevTimestampMs: Long,
        prevBearingDeg: Float,
        prevHasHeadingLock: Boolean,
        hasReportedSpeed: Boolean,
        reportedSpeedMps: Float,
        hasReportedBearing: Boolean,
        reportedBearingDeg: Float,
        anchorLat: Double,
        anchorLng: Double,
        anchorTimestampMs: Long
    ): ResolvedHeadingUpdate {
        val hasAnchor = anchorTimestampMs > 0L
        val anchorDistM = if (hasAnchor) haversineMeters(anchorLat, anchorLng, lat, lng) else 0.0
        val dtAnchorSec = if (hasAnchor && timestampMs > anchorTimestampMs) {
            (timestampMs - anchorTimestampMs) / 1000f
        } else {
            0f
        }
        val dtStepSec = if (hasPrevFix && prevTimestampMs > 0L && timestampMs > prevTimestampMs) {
            (timestampMs - prevTimestampMs) / 1000f
        } else {
            0f
        }
        val stepDistM = if (hasPrevFix) haversineMeters(prevLat, prevLng, lat, lng) else 0.0

        val reportedSpeedKmh = if (hasReportedSpeed && reportedSpeedMps >= 0f && reportedSpeedMps.isFinite()) {
            (reportedSpeedMps * 3.6f).coerceIn(0f, 199f)
        } else {
            0f
        }
        val derivedAnchorSpeedKmh = if (dtAnchorSec in 0.5f..30.0f && anchorDistM >= HEADING_ANCHOR_STEP_M) {
            ((anchorDistM / dtAnchorSec) * 3.6).toFloat().coerceIn(0f, 199f)
        } else {
            0f
        }
        val derivedStepSpeedKmh = if (dtStepSec in 0.25f..15.0f && stepDistM >= 2.0) {
            ((stepDistM / dtStepSec) * 3.6).toFloat().coerceIn(0f, 199f)
        } else {
            0f
        }
        val speedKmh = maxOf(
            reportedSpeedKmh,
            derivedAnchorSpeedKmh,
            if (!hasReportedSpeed || reportedSpeedKmh < 0.5f) derivedStepSpeedKmh else 0f
        )

        val movedFromAnchor = hasAnchor && anchorDistM >= HEADING_ANCHOR_STEP_M
        val isMoving = speedKmh >= 3.5f || movedFromAnchor
        val courseFromAnchor = if (movedFromAnchor) {
            bearingDegrees(anchorLat, anchorLng, lat, lng)
        } else {
            null
        }

        val nextAnchorLat: Double
        val nextAnchorLng: Double
        val nextAnchorTs: Long
        if (!hasAnchor || movedFromAnchor || (!isMoving && dtAnchorSec > 10.0f)) {
            nextAnchorLat = lat
            nextAnchorLng = lng
            nextAnchorTs = timestampMs
        } else {
            nextAnchorLat = anchorLat
            nextAnchorLng = anchorLng
            nextAnchorTs = anchorTimestampMs
        }

        val rawTarget: Float? = if (!isMoving) {
            null
        } else if (hasReportedBearing && reportedBearingDeg.isFinite()) {
            val normReported = ((reportedBearingDeg % 360f) + 360f) % 360f
            if (normReported < 0.01f) {
                if (courseFromAnchor != null) {
                    val northDelta = abs(((courseFromAnchor + 540f) % 360f) - 180f)
                    if (northDelta > 25f) courseFromAnchor else 0f
                } else {
                    null
                }
            } else {
                normReported
            }
        } else {
            courseFromAnchor
        }

        val nextBearing: Float
        val nextHasLock: Boolean
        if (rawTarget != null) {
            if (!prevHasHeadingLock) {
                nextBearing = rawTarget
            } else {
                val diff = ((rawTarget - prevBearingDeg + 540f) % 360f) - 180f
                val alpha = if (abs(diff) >= 25f) 0.75f else 0.55f
                nextBearing = ((prevBearingDeg + diff * alpha) + 360f) % 360f
            }
            nextHasLock = true
        } else {
            nextBearing = prevBearingDeg
            nextHasLock = prevHasHeadingLock
        }

        return ResolvedHeadingUpdate(
            bearingDeg = nextBearing,
            speedKmh = speedKmh,
            hasHeadingLock = nextHasLock,
            anchorLat = nextAnchorLat,
            anchorLng = nextAnchorLng,
            anchorTimestampMs = nextAnchorTs
        )
    }

    fun haversineMeters(lat1: Double, lng1: Double, lat2: Double, lng2: Double): Double {
        val dLat = Math.toRadians(lat2 - lat1)
        val dLng = Math.toRadians(lng2 - lng1)
        val rLat1 = Math.toRadians(lat1)
        val rLat2 = Math.toRadians(lat2)
        val a = sin(dLat / 2.0).pow(2.0) + cos(rLat1) * cos(rLat2) * sin(dLng / 2.0).pow(2.0)
        val c = 2.0 * atan2(sqrt(a), sqrt(max(0.0, 1.0 - a)))
        return EARTH_RADIUS_M * c
    }

    fun bearingDegrees(lat1: Double, lng1: Double, lat2: Double, lng2: Double): Float {
        val phi1 = Math.toRadians(lat1)
        val phi2 = Math.toRadians(lat2)
        val dLambda = Math.toRadians(lng2 - lng1)
        val y = sin(dLambda) * cos(phi2)
        val x = cos(phi1) * sin(phi2) - sin(phi1) * cos(phi2) * cos(dLambda)
        return ((Math.toDegrees(atan2(y, x)) + 360.0) % 360.0).toFloat()
    }

    fun lngToNormX(lng: Double): Double = (lng + 180.0) / 360.0

    fun latToNormY(lat: Double): Double {
        val clampedLat = lat.coerceIn(-85.05112878, 85.05112878)
        val rad = Math.toRadians(clampedLat)
        return (1.0 - ln(tan(rad) + 1.0 / cos(rad)) / PI) / 2.0
    }

    fun latLngToWorldPixel(lat: Double, lng: Double, zoom: Int): Pair<Double, Double> {
        val scale = 256.0 * (1 shl zoom.coerceIn(1, 20))
        return (lngToNormX(lng) * scale) to (latToNormY(lat) * scale)
    }

    fun decodePolyline6(encoded: String, precision: Double = 1e6): List<GeoPoint> {
        if (encoded.isBlank()) return emptyList()
        val points = ArrayList<GeoPoint>()
        var index = 0
        val len = encoded.length
        var lat = 0L
        var lng = 0L
        while (index < len) {
            var b: Int
            var shift = 0
            var result = 0L
            do {
                if (index >= len) return points
                b = encoded[index++].code - 63
                result = result or ((b and 0x1F).toLong() shl shift)
                shift += 5
            } while (b >= 0x20)
            val dLat = if ((result and 1L) != 0L) (result shr 1).inv() else (result shr 1)
            lat += dLat

            shift = 0
            result = 0L
            do {
                if (index >= len) return points
                b = encoded[index++].code - 63
                result = result or ((b and 0x1F).toLong() shl shift)
                shift += 5
            } while (b >= 0x20)
            val dLng = if ((result and 1L) != 0L) (result shr 1).inv() else (result shr 1)
            lng += dLng

            points.add(GeoPoint(lat / precision, lng / precision))
        }
        return points
    }

    fun parseSharedMapInput(rawText: String?): ParsedMapTarget? {
        val text = rawText?.trim() ?: return null
        if (text.isBlank()) return null

        val urlMatch = Regex("""https?://\S+""", RegexOption.IGNORE_CASE).find(text)?.value
            ?.trimEnd(',', '.', ')', ']')
        if (urlMatch != null) {
            val lower = urlMatch.lowercase(Locale.ROOT)
            if (lower.contains("maps.app.goo.gl") || lower.contains("goo.gl/maps")) {
                val hintLabel = extractLabelAroundUrl(text, urlMatch) ?: "Shared Pin"
                return ParsedMapTarget(label = hintLabel, urlToResolve = urlMatch)
            }
            parseGoogleMapsUrl(urlMatch)?.let { parsed ->
                val customPrefix = extractLabelAroundUrl(text, urlMatch)
                return if (!customPrefix.isNullOrBlank() && parsed.label == "Destination") {
                    parsed.copy(label = customPrefix)
                } else {
                    parsed
                }
            }
        }

        if (text.startsWith("geo:", ignoreCase = true)) {
            val withoutScheme = text.substring(4)
            val qIdx = withoutScheme.indexOf('?')
            val coordsPart = if (qIdx >= 0) withoutScheme.substring(0, qIdx) else withoutScheme
            val queryPart = if (qIdx >= 0) withoutScheme.substring(qIdx + 1) else ""
            val qParam = extractQueryParam(queryPart, "q")
            parseLatLngPair(coordsPart)?.let { (la, ln) ->
                if (NavigationIntentLauncher.hasValidCoordinates(la, ln)) {
                    val label = qParam?.let { cleanLabelFromQuery(it) } ?: "Shared Location"
                    return ParsedMapTarget(label = label, lat = la, lng = ln)
                }
            }
            if (!qParam.isNullOrBlank()) {
                parseLatLngPair(qParam)?.let { (la, ln) ->
                    return ParsedMapTarget(label = "Shared Location", lat = la, lng = ln)
                }
                return ParsedMapTarget(label = qParam.take(48), query = qParam)
            }
        }

        if (text.startsWith("google.navigation:", ignoreCase = true)) {
            val q = extractQueryParam(text.substringAfter(':', ""), "q")
            if (!q.isNullOrBlank()) {
                parseLatLngPair(q)?.let { (la, ln) ->
                    return ParsedMapTarget(label = "Navigation Target", lat = la, lng = ln)
                }
                return ParsedMapTarget(label = q.take(48), query = q)
            }
        }

        parseLatLngPair(text)?.let { (la, ln) ->
            val label = cleanLabelFromQuery(text) ?: String.format(Locale.US, "%.4f, %.4f", la, ln)
            return ParsedMapTarget(label = label, lat = la, lng = ln)
        }

        return ParsedMapTarget(label = text.take(48), query = text)
    }

    fun parseGoogleMapsUrl(url: String): ParsedMapTarget? {
        val placeLabel = Regex("""/maps/place/([^/@?]+)""", RegexOption.IGNORE_CASE)
            .find(url)?.groupValues?.getOrNull(1)
            ?.let { safeUrlDecode(it.replace('+', ' ')).trim() }
            ?.takeIf { it.isNotBlank() }

        // Exact pin coordinates inside Google Maps URL data blocks: !3d<lat>!4d<lng>
        val bangPin = Regex("""!3d(-?\d+(?:\.\d+)?)!4d(-?\d+(?:\.\d+)?)""").find(url)
        if (bangPin != null) {
            val la = bangPin.groupValues[1].toDoubleOrNull()
            val ln = bangPin.groupValues[2].toDoubleOrNull()
            if (la != null && ln != null && NavigationIntentLauncher.hasValidCoordinates(la, ln)) {
                return ParsedMapTarget(label = placeLabel ?: "Destination", lat = la, lng = ln)
            }
        }

        val queryString = url.substringAfter('?', "")
        val qValue = extractQueryParam(queryString, "destination")
            ?: extractQueryParam(queryString, "daddr")
            ?: extractQueryParam(queryString, "q")
            ?: extractQueryParam(queryString, "query")
        if (!qValue.isNullOrBlank()) {
            parseLatLngPair(qValue)?.let { (la, ln) ->
                return ParsedMapTarget(label = placeLabel ?: "Destination", lat = la, lng = ln)
            }
        }

        // Support for directions URL: /maps/dir/.../<destination>
        val dirIdx = url.indexOf("/maps/dir/", ignoreCase = true)
        if (dirIdx >= 0) {
            val pathAfter = url.substring(dirIdx + 10).substringBefore('?').substringBefore('#')
            val segments = pathAfter.split('/').filter { seg ->
                seg.isNotBlank() && !seg.startsWith("@") && !seg.startsWith("data=")
            }
            if (segments.isNotEmpty()) {
                val destSeg = safeUrlDecode(segments.last().replace('+', ' ')).trim()
                if (destSeg.isNotBlank()) {
                    parseLatLngPair(destSeg)?.let { (la, ln) ->
                        return ParsedMapTarget(label = "Destination", lat = la, lng = ln)
                    }
                    return ParsedMapTarget(label = destSeg.take(48), query = destSeg)
                }
            }
        }

        // Viewport center @lat,lng
        val atCoords = Regex("""@(-?\d+(?:\.\d+)?),(-?\d+(?:\.\d+)?)""").find(url)
        if (atCoords != null) {
            val la = atCoords.groupValues[1].toDoubleOrNull()
            val ln = atCoords.groupValues[2].toDoubleOrNull()
            if (la != null && ln != null && NavigationIntentLauncher.hasValidCoordinates(la, ln)) {
                return ParsedMapTarget(label = placeLabel ?: "Destination", lat = la, lng = ln)
            }
        }

        if (!qValue.isNullOrBlank()) {
            return ParsedMapTarget(label = (placeLabel ?: qValue).take(48), query = qValue)
        }
        if (!placeLabel.isNullOrBlank()) {
            return ParsedMapTarget(label = placeLabel.take(48), query = placeLabel)
        }
        return null
    }

    fun mapOsrmManeuver(type: String?, modifier: String?): Maneuver {
        val t = type?.lowercase(Locale.ROOT)?.trim().orEmpty()
        val m = modifier?.lowercase(Locale.ROOT)?.trim().orEmpty()
        return when (t) {
            "arrive" -> Maneuver.DESTINATION_REACHED
            "roundabout", "rotary", "exit roundabout", "exit rotary" -> {
                if (m.contains("left")) Maneuver.ROUNDABOUT_LEFT else Maneuver.ROUNDABOUT_RIGHT
            }
            "fork" -> if (m.contains("left")) Maneuver.FORK_LEFT else Maneuver.FORK_RIGHT
            "off ramp", "on ramp" -> if (m.contains("left")) Maneuver.RAMP_LEFT else Maneuver.RAMP_RIGHT
            "merge" -> Maneuver.MERGE
            "depart" -> Maneuver.STRAIGHT
            "end of road", "turn", "new name", "continue", "notification" -> when (m) {
                "uturn" -> Maneuver.U_TURN_RIGHT
                "sharp left" -> Maneuver.TURN_SHARP_LEFT
                "slight left" -> Maneuver.TURN_SLIGHT_LEFT
                "left" -> Maneuver.TURN_LEFT
                "sharp right" -> Maneuver.TURN_SHARP_RIGHT
                "slight right" -> Maneuver.TURN_SLIGHT_RIGHT
                "right" -> Maneuver.TURN_RIGHT
                else -> Maneuver.STRAIGHT
            }
            else -> when {
                m.contains("uturn") -> Maneuver.U_TURN_RIGHT
                m.contains("sharp left") -> Maneuver.TURN_SHARP_LEFT
                m.contains("slight left") -> Maneuver.TURN_SLIGHT_LEFT
                m.contains("left") -> Maneuver.TURN_LEFT
                m.contains("sharp right") -> Maneuver.TURN_SHARP_RIGHT
                m.contains("slight right") -> Maneuver.TURN_SLIGHT_RIGHT
                m.contains("right") -> Maneuver.TURN_RIGHT
                else -> Maneuver.STRAIGHT
            }
        }
    }

    fun parseOsrmRouteResponse(
        rawJson: String,
        destinationLabel: String,
        origin: GeoPoint,
        destination: GeoPoint
    ): ActiveRoutePlan? {
        return try {
            val root = JSONObject(rawJson)
            if (root.optString("code") != "Ok") return null
            val routes = root.optJSONArray("routes") ?: return null
            if (routes.length() == 0) return null
            val route0 = routes.getJSONObject(0)
            val geometry = route0.optString("geometry")
            val polyline = decodePolyline6(geometry)
            if (polyline.size < 2) return null

            val cumulative = DoubleArray(polyline.size)
            for (i in 1 until polyline.size) {
                cumulative[i] = cumulative[i - 1] + haversineMeters(
                    polyline[i - 1].lat, polyline[i - 1].lng,
                    polyline[i].lat, polyline[i].lng
                )
            }

            val totalDist = route0.optDouble("distance", cumulative.last())
            val totalDur = route0.optDouble("duration", totalDist / 10.0)
            val parsedSteps = ArrayList<RouteStepPlan>()
            val legs = route0.optJSONArray("legs")
            var cursorDist = 0.0
            if (legs != null) {
                for (l in 0 until legs.length()) {
                    val stepsArr = legs.getJSONObject(l).optJSONArray("steps") ?: continue
                    for (s in 0 until stepsArr.length()) {
                        val st = stepsArr.getJSONObject(s)
                        val mObj = st.optJSONObject("maneuver") ?: JSONObject()
                        val mType = mObj.optString("type")
                        val mMod = mObj.optString("modifier")
                        val exitNum = mObj.optInt("exit", 0)
                        val locArr = mObj.optJSONArray("location")
                        val stLoc = if (locArr != null && locArr.length() >= 2) {
                            GeoPoint(locArr.getDouble(1), locArr.getDouble(0))
                        } else {
                            polyline.first()
                        }
                        val stepDist = st.optDouble("distance", 0.0).coerceAtLeast(0.0)
                        val stepDur = st.optDouble("duration", 0.0).coerceAtLeast(0.0)
                        val roadName = st.optString("name", "").trim()
                        val maneuver = mapOsrmManeuver(mType, mMod)
                        val title = roadName.ifBlank { maneuver.description }
                        parsedSteps.add(
                            RouteStepPlan(
                                maneuver = maneuver,
                                instructionTitle = title,
                                streetName = roadName.ifBlank { destinationLabel },
                                distanceMeters = stepDist,
                                durationSeconds = stepDur,
                                startLocation = stLoc,
                                cumulativeMetersAtStepStart = cursorDist,
                                cumulativeMetersAtStepEnd = cursorDist + stepDist,
                                roundaboutExit = exitNum
                            )
                        )
                        cursorDist += stepDist
                    }
                }
            }
            if (parsedSteps.isEmpty()) return null

            ActiveRoutePlan(
                destinationLabel = destinationLabel,
                destination = destination,
                origin = origin,
                polyline = polyline,
                cumulativeMeters = cumulative,
                steps = parsedSteps,
                totalDistanceMeters = totalDist,
                totalDurationSeconds = totalDur
            )
        } catch (_: Exception) {
            null
        }
    }

    fun computeRouteProgress(
        route: ActiveRoutePlan,
        lat: Double,
        lng: Double,
        speedMps: Float,
        nowMs: Long = System.currentTimeMillis()
    ): RouteProgressSnapshot {
        val poly = route.polyline
        var bestSegDistM = Double.MAX_VALUE
        var bestCumDistM = 0.0

        val cosLat = cos(Math.toRadians(lat)).coerceAtLeast(0.2)
        for (i in 0 until poly.lastIndex) {
            val a = poly[i]
            val b = poly[i + 1]
            val dxAB = (b.lng - a.lng) * cosLat
            val dyAB = b.lat - a.lat
            val lenSq = dxAB * dxAB + dyAB * dyAB
            val t = if (lenSq > 1e-12) {
                val dxAP = (lng - a.lng) * cosLat
                val dyAP = lat - a.lat
                ((dxAP * dxAB + dyAP * dyAB) / lenSq).coerceIn(0.0, 1.0)
            } else {
                0.0
            }
            val projLat = a.lat + t * (b.lat - a.lat)
            val projLng = a.lng + t * (b.lng - a.lng)
            val d = haversineMeters(lat, lng, projLat, projLng)
            if (d < bestSegDistM) {
                bestSegDistM = d
                val segLen = route.cumulativeMeters[i + 1] - route.cumulativeMeters[i]
                bestCumDistM = route.cumulativeMeters[i] + t * segLen
            }
        }

        val totalPolyLen = route.cumulativeMeters.lastOrNull() ?: route.totalDistanceMeters
        val distToDestM = max(
            0.0,
            min(
                haversineMeters(lat, lng, route.destination.lat, route.destination.lng),
                totalPolyLen - bestCumDistM
            )
        )
        val arrived = distToDestM <= ARRIVAL_THRESHOLD_M ||
            haversineMeters(lat, lng, route.destination.lat, route.destination.lng) <= ARRIVAL_THRESHOLD_M

        val scaleFactor = if (totalPolyLen > 1.0) route.totalDistanceMeters / totalPolyLen else 1.0
        val scaledProgressM = bestCumDistM * scaleFactor

        var nextStepIdx = route.steps.lastIndex
        for (idx in route.steps.indices) {
            if (route.steps[idx].cumulativeMetersAtStepStart > scaledProgressM + 10.0) {
                nextStepIdx = idx
                break
            }
        }
        if (arrived) {
            nextStepIdx = route.steps.lastIndex
        }
        val currentStep = route.steps[(nextStepIdx - 1).coerceAtLeast(0)]
        val upcomingStep = route.steps[nextStepIdx]

        val distToNextTurn = if (arrived) {
            0
        } else {
            max(0, (upcomingStep.cumulativeMetersAtStepStart - scaledProgressM).roundToInt())
        }

        val remTotalM = if (arrived) 0 else max(0, (route.totalDistanceMeters - scaledProgressM).roundToInt())
        val avgSpeed = if (speedMps > 2.5f) speedMps.toDouble() else 9.7 // ~35 km/h urban motorcycle fallback
        val ratio = if (route.totalDistanceMeters > 1.0) remTotalM / route.totalDistanceMeters else 0.0
        val osrmRemainingSec = (route.totalDurationSeconds * ratio).roundToInt()
        val liveRemainingSec = if (speedMps > 4.0f) {
            ((osrmRemainingSec + (remTotalM / avgSpeed)) / 2.0).roundToInt()
        } else {
            osrmRemainingSec
        }

        val etaZoned = Instant.ofEpochMilli(nowMs + liveRemainingSec * 1000L).atZone(ZoneId.systemDefault())
        val hr24 = etaZoned.hour
        val hr12 = (hr24 % 12).let { if (it == 0) 12 else it }
        val min = etaZoned.minute
        val isAm = hr24 < 12

        val streetLabel = if (arrived) {
            route.destinationLabel
        } else {
            upcomingStep.streetName.ifBlank { currentStep.streetName }
        }
        val parsed = ParsedNavigationStep(
            maneuver = if (arrived) Maneuver.DESTINATION_REACHED else upcomingStep.maneuver,
            distanceMeters = distToNextTurn,
            totalDistanceMeters = remTotalM,
            streetName = streetLabel,
            rawDistanceText = formatDistanceMeters(distToNextTurn),
            etaHour = hr12,
            etaMinute = min,
            etaIsAm = isAm,
            roundaboutExit = upcomingStep.roundaboutExit
        )

        val isOffRoute = bestSegDistM > OFF_ROUTE_REROUTE_THRESHOLD_M
        val distToUpcomingStepM = upcomingStep.startLocation.let { st ->
            haversineMeters(lat, lng, st.lat, st.lng)
        }
        val isOvershootTurn = speedMps >= 1.5f && bestSegDistM > 22.0 &&
            distToNextTurn in 1..80 &&
            distToUpcomingStepM > 28.0

        val isRerouteNeeded = !arrived && (isOffRoute || isOvershootTurn)

        return RouteProgressSnapshot(
            nextStep = parsed,
            activeStepIndex = nextStepIdx,
            distanceToNextTurnMeters = distToNextTurn,
            remainingTotalMeters = remTotalM,
            remainingDurationSeconds = liveRemainingSec,
            offRouteMeters = bestSegDistM,
            arrived = arrived,
            isRerouteNeeded = isRerouteNeeded
        )
    }

    fun formatDistanceMeters(meters: Int): String {
        return when {
            meters >= 10_000 -> String.format(Locale.US, "%.0f km", meters / 1000f)
            meters >= 1000 -> String.format(Locale.US, "%.1f km", meters / 1000f)
            else -> "$meters m"
        }
    }

    fun formatEtaDuration(seconds: Int): String {
        val mins = (seconds / 60).coerceAtLeast(1)
        val h = mins / 60
        val m = mins % 60
        return if (h > 0) "${h}h ${m}m" else "$mins min"
    }

    fun parseRecentDests(jsonStr: String): List<RecentDestination> {
        if (jsonStr.isBlank() || jsonStr == "[]") return emptyList()
        val list = mutableListOf<RecentDestination>()
        try {
            val arr = JSONArray(jsonStr)
            for (i in 0 until arr.length()) {
                val obj = arr.optJSONObject(i) ?: continue
                val name = obj.optString("name").trim()
                val lat = obj.optDouble("lat", Double.NaN)
                val lng = obj.optDouble("lng", Double.NaN)
                val ts = obj.optLong("ts", System.currentTimeMillis())
                if (name.isNotBlank() && !lat.isNaN() && !lng.isNaN()) {
                    list.add(RecentDestination(name, lat, lng, ts))
                }
            }
        } catch (_: Exception) {}
        return list
    }

    fun appendRecentDest(jsonStr: String, dest: RecentDestination, maxCount: Int = 8): String {
        val existing = parseRecentDests(jsonStr).toMutableList()
        existing.removeAll { it.name.equals(dest.name, ignoreCase = true) }
        existing.add(0, dest)
        val trimmed = existing.take(maxCount)
        val arr = JSONArray()
        for (d in trimmed) {
            arr.put(JSONObject().apply {
                put("name", d.name)
                put("lat", d.lat)
                put("lng", d.lng)
                put("ts", d.timestamp)
            })
        }
        return arr.toString()
    }

    fun parsePhotonSearchResults(
        jsonStr: String,
        originLat: Double? = null,
        originLng: Double? = null,
        maxResults: Int = 8
    ): List<PlaceSuggestion> {
        val out = ArrayList<PlaceSuggestion>()
        try {
            val features = JSONObject(jsonStr).optJSONArray("features") ?: return out
            for (i in 0 until features.length()) {
                val feat = features.optJSONObject(i) ?: continue
                val coords = feat.optJSONObject("geometry")?.optJSONArray("coordinates") ?: continue
                if (coords.length() < 2) continue
                val lng = coords.optDouble(0, Double.NaN)
                val lat = coords.optDouble(1, Double.NaN)
                if (!NavigationIntentLauncher.hasValidCoordinates(lat, lng)) continue

                val props = feat.optJSONObject("properties") ?: JSONObject()
                val rawName = props.optString("name").trim()
                val street = listOfNotNull(
                    props.optString("housenumber").trim().takeIf { it.isNotBlank() },
                    props.optString("street").trim().takeIf { it.isNotBlank() }
                ).joinToString(" ")
                val area = listOf(
                    props.optString("suburb").trim(),
                    props.optString("district").trim(),
                    props.optString("locality").trim(),
                    props.optString("city").trim(),
                    props.optString("county").trim(),
                    props.optString("state").trim()
                ).filter { it.isNotBlank() }

                val title = rawName.ifBlank { street }.ifBlank { area.firstOrNull() ?: "Pinned Location" }
                val subParts = LinkedHashSet<String>()
                if (street.isNotBlank() && !street.equals(title, ignoreCase = true)) subParts.add(street)
                for (token in area) {
                    if (!token.equals(title, ignoreCase = true) && subParts.size < 3) {
                        subParts.add(token)
                    }
                }
                val subtitle = subParts.joinToString(", ").ifBlank {
                    props.optString("country").trim().ifBlank {
                        String.format(Locale.US, "%.4f, %.4f", lat, lng)
                    }
                }

                val distM = if (originLat != null && originLng != null &&
                    NavigationIntentLauncher.hasValidCoordinates(originLat, originLng)
                ) {
                    haversineMeters(originLat, originLng, lat, lng)
                } else null

                val duplicate = out.any { existing ->
                    existing.title.equals(title, ignoreCase = true) &&
                        haversineMeters(existing.lat, existing.lng, lat, lng) < 80.0
                }
                if (!duplicate) {
                    out.add(PlaceSuggestion(title, subtitle, lat, lng, distM, source = "search"))
                    if (out.size >= maxResults) break
                }
            }
        } catch (_: Exception) {
        }
        return out
    }

    fun parseNominatimSearchResults(
        jsonStr: String,
        originLat: Double? = null,
        originLng: Double? = null,
        maxResults: Int = 6
    ): List<PlaceSuggestion> {
        val out = ArrayList<PlaceSuggestion>()
        try {
            val arr = JSONArray(jsonStr)
            for (i in 0 until arr.length()) {
                val obj = arr.optJSONObject(i) ?: continue
                val lat = obj.optString("lat").toDoubleOrNull() ?: continue
                val lng = obj.optString("lon").toDoubleOrNull() ?: continue
                if (!NavigationIntentLauncher.hasValidCoordinates(lat, lng)) continue

                val display = obj.optString("display_name").trim()
                val shortName = obj.optString("name").trim()
                val parts = display.split(',').map { it.trim() }.filter { it.isNotBlank() }
                val title = shortName.ifBlank { parts.firstOrNull() ?: "Pinned Location" }
                val subtitle = parts.filterNot { it.equals(title, ignoreCase = true) }
                    .take(3)
                    .joinToString(", ")
                    .ifBlank { String.format(Locale.US, "%.4f, %.4f", lat, lng) }

                val distM = if (originLat != null && originLng != null &&
                    NavigationIntentLauncher.hasValidCoordinates(originLat, originLng)
                ) {
                    haversineMeters(originLat, originLng, lat, lng)
                } else null

                val duplicate = out.any { existing ->
                    existing.title.equals(title, ignoreCase = true) &&
                        haversineMeters(existing.lat, existing.lng, lat, lng) < 80.0
                }
                if (!duplicate) {
                    out.add(PlaceSuggestion(title, subtitle, lat, lng, distM, source = "search"))
                    if (out.size >= maxResults) break
                }
            }
        } catch (_: Exception) {
        }
        return out
    }

    private fun extractLabelAroundUrl(fullText: String, url: String): String? {
        val routeMatch = Regex("""(?i)(?:shared route\s+)?from\s+.*?\s+to\s+([^.\n\r]+?)(?:\s+via\b|[.\n\r]|$)""").find(fullText)
        if (routeMatch != null) {
            val dest = routeMatch.groupValues[1].trim()
            if (dest.length in 2..48) return dest
        }

        val before = fullText.substringBefore(url).trim()
            .removePrefix("Dropped pin")
            .trim(' ', '-', ':', '\n', '\r')
        val firstLine = before.lines().map { it.trim() }.firstOrNull {
            it.isNotBlank() && !it.startsWith("http", ignoreCase = true) &&
                    !it.startsWith("Shared route", ignoreCase = true) &&
                    !it.startsWith("Dropped pin", ignoreCase = true)
        }
        if (firstLine != null && firstLine.length in 2..48) return firstLine
        if (before.length in 2..48) return before
        return null
    }

    private fun extractQueryParam(queryString: String, key: String): String? {
        if (queryString.isBlank()) return null
        for (pair in queryString.split('&')) {
            val eq = pair.indexOf('=')
            if (eq <= 0) continue
            val k = pair.substring(0, eq)
            if (k.equals(key, ignoreCase = true)) {
                return safeUrlDecode(pair.substring(eq + 1))
            }
        }
        return null
    }

    private fun parseLatLngPair(raw: String): Pair<Double, Double>? {
        val m = Regex("""^\s*(-?\d+(?:\.\d+)?)\s*,\s*(-?\d+(?:\.\d+)?)(?:\s*\(.*\))?\s*$""").find(raw) ?: return null
        val la = m.groupValues[1].toDoubleOrNull() ?: return null
        val ln = m.groupValues[2].toDoubleOrNull() ?: return null
        if (!NavigationIntentLauncher.hasValidCoordinates(la, ln)) return null
        return la to ln
    }

    private fun cleanLabelFromQuery(raw: String): String? {
        val paren = Regex("""\(([^)]+)\)""").find(raw)?.groupValues?.getOrNull(1)?.trim()
        if (!paren.isNullOrBlank()) return paren.take(48)
        if (parseLatLngPair(raw) != null) return null
        return raw.trim().takeIf { it.isNotBlank() }?.take(48)
    }

    private fun safeUrlDecode(value: String): String {
        return try {
            URLDecoder.decode(value, "UTF-8")
        } catch (_: Exception) {
            value
        }
    }
}

class OsmTileCache(private val context: Context) {

    private data class TileFailure(
        val attempts: Int,
        val retryAfterElapsedMs: Long
    )

    private val ramCache = object : LruCache<String, Bitmap>(48) {}
    private val inFlight = ConcurrentHashMap.newKeySet<String>()
    private val failedTiles = ConcurrentHashMap<String, TileFailure>()
    private val fetchExecutor = Executors.newFixedThreadPool(3) { r ->
        Thread(r, "OsmTileFetchThread").apply { isDaemon = true }
    }
    private val diskDir = File(context.cacheDir, "osm_tiles_v2").apply { mkdirs() }
    private val lastPruneMs = java.util.concurrent.atomic.AtomicLong(0L)
    private val diskPruneLock = Any()
    private val decodeOptionsThreadLocal = object : ThreadLocal<BitmapFactory.Options>() {
        override fun initialValue(): BitmapFactory.Options = BitmapFactory.Options().apply {
            inPreferredConfig = Bitmap.Config.RGB_565
        }
    }

    fun getOrRequestTile(
        zoom: Int,
        tileX: Int,
        tileY: Int,
        onTileLoaded: () -> Unit
    ): Bitmap? {
        val n = 1 shl zoom
        if (tileY < 0 || tileY >= n) return null
        val wrappedX = ((tileX % n) + n) % n
        val key = "osm_${zoom}_${wrappedX}_${tileY}"

        ramCache.get(key)?.takeIf { !it.isRecycled }?.let { return it }

        val nowElapsed = SystemClock.elapsedRealtime()
        val failure = failedTiles[key]
        if (failure != null && nowElapsed < failure.retryAfterElapsedMs) {
            return null
        }

        if (inFlight.add(key)) {
            fetchExecutor.execute {
                try {
                    val file = File(diskDir, "$key.png")
                    val decodeOpts = decodeOptionsThreadLocal.get() ?: BitmapFactory.Options().apply {
                        inPreferredConfig = Bitmap.Config.RGB_565
                    }
                    val decoded = if (file.exists() && file.length() > 100L) {
                        BitmapFactory.decodeFile(file.absolutePath, decodeOpts)
                    } else {
                        val fetched = CellularNetworkHttp.getBytes(
                            context = context,
                            url = "https://tile.openstreetmap.org/$zoom/$wrappedX/$tileY.png",
                            connectTimeoutMs = 3500,
                            readTimeoutMs = 4500,
                            maxBytes = 512 * 1024
                        ) ?: CellularNetworkHttp.getBytes(
                            context = context,
                            url = "https://a.tile.openstreetmap.fr/hot/$zoom/$wrappedX/$tileY.png",
                            connectTimeoutMs = 3500,
                            readTimeoutMs = 4500,
                            maxBytes = 512 * 1024
                        )
                        if (fetched != null && fetched.size > 100) {
                            failedTiles.remove(key)
                            writeTileAtomically(file, fetched)
                            pruneDiskCacheIfNeeded()
                            BitmapFactory.decodeByteArray(fetched, 0, fetched.size, decodeOpts)
                        } else {
                            val nextAttempts = (failedTiles[key]?.attempts ?: 0) + 1
                            val backoffMs = (5_000L shl (nextAttempts - 1).coerceAtMost(4)).coerceAtMost(60_000L)
                            failedTiles[key] = TileFailure(
                                attempts = nextAttempts,
                                retryAfterElapsedMs = SystemClock.elapsedRealtime() + backoffMs
                            )
                            null
                        }
                    }

                    if (decoded != null) {
                        failedTiles.remove(key)
                        ramCache.put(key, decoded)
                        onTileLoaded()
                    }
                } catch (_: Exception) {
                } finally {
                    inFlight.remove(key)
                }
            }
        }
        return null
    }

    private fun writeTileAtomically(target: File, data: ByteArray) {
        val tmp = File(diskDir, "${target.name}.tmp.${Thread.currentThread().id}")
        try {
            tmp.writeBytes(data)
            if (target.exists()) target.delete()
            if (!tmp.renameTo(target)) {
                tmp.delete()
            }
        } catch (_: Exception) {
            try {
                tmp.delete()
            } catch (_: Exception) {
            }
        }
    }

    private fun pruneDiskCacheIfNeeded() {
        val prev = lastPruneMs.get()
        val now = SystemClock.elapsedRealtime()
        if (now - prev < 30_000L || !lastPruneMs.compareAndSet(prev, now)) return
        synchronized(diskPruneLock) {
            try {
                val files = diskDir.listFiles() ?: return
                var totalBytes = files.sumOf { it.length() }
                if (totalBytes <= 14L * 1024L * 1024L) return
                val sorted = files.sortedBy { it.lastModified() }
                for (f in sorted) {
                    if (totalBytes <= 10L * 1024L * 1024L) break
                    val len = f.length()
                    if (f.delete()) totalBytes -= len
                }
            } catch (_: Exception) {
            }
        }
    }
}

class TftNavigationMapEngine private constructor(private val context: Context) {

    companion object {
        private const val TAG = "TftNavMapEngine"
        private const val REROUTE_COOLDOWN_MS = 3_500L
        private const val ARRIVAL_CLEAR_DELAY_MS = 8_000L
        private val CONTROLS_HDG = arrayOf("+", "-", "HDG")
        private val CONTROLS_NORTH = arrayOf("+", "-", "N↑")

        // Precompiled high-contrast color palette (zero string parsing/allocations in 15-20 FPS loop)
        private const val COLOR_BG_DARK = 0xFF0B0F17.toInt()
        private const val COLOR_BG_DAYLIGHT = 0xFFE8ECEF.toInt()
        private const val COLOR_MAP_NIGHT_BG = 0xFF0D1117.toInt()
        private const val COLOR_ROUTE_CASING_DAY = 0xFF0F172A.toInt()
        private const val COLOR_ROUTE_FILL_DAY = 0xFF0284C7.toInt()
        private const val COLOR_ROUTE_CASING_NIGHT = 0xFF1E293B.toInt()
        private const val COLOR_ROUTE_FILL_NIGHT = 0xFF38BDF8.toInt()
        private const val COLOR_BORDER_REROUTING = 0xFFF59E0B.toInt()
        private const val COLOR_MARKER_HALO = 0x4038BDF8.toInt()
        private const val COLOR_DEST_PIN = 0xFFEF4444.toInt()
        private const val COLOR_ALERT_CALL = 0xFFDC2626.toInt()
        private const val COLOR_ALERT_SMS = 0xFF0284C7.toInt()
        private const val COLOR_ALERT_WA = 0xFF059669.toInt()
        private const val COLOR_TOAST_BG = 0xE61D4ED8.toInt()
        private const val COLOR_GRID_DARK = 0xFF243044.toInt()
        private const val COLOR_GRID_LIGHT = 0xFFCBD5E1.toInt()
        private const val COLOR_FALLBACK_GRID_DAY = 0xFFD1D5DB.toInt()
        private const val COLOR_FALLBACK_GRID_NIGHT = 0xFF1E293B.toInt()
        private const val COLOR_CARD_DAY = 0xFF0A3E34.toInt()
        private const val COLOR_CARD_NIGHT = 0xFF0F5145.toInt()
        private const val COLOR_BORDER_IMMINENT = 0xFF10B981.toInt()
        private const val COLOR_BORDER_NORMAL = 0xFF34D399.toInt()
        private const val COLOR_SUBTEXT_LIGHT = 0xFFE2E8F0.toInt()
        private const val COLOR_TEXT_ACCENT = 0xFF6EE7B7.toInt()
        private const val COLOR_STATUS_DAY = 0xE61E293B.toInt()
        private const val COLOR_STATUS_NIGHT = 0xDF111827.toInt()
        private const val COLOR_STATUS_BORDER = 0xFF475569.toInt()
        private const val COLOR_PILL_DAY_BG = 0xE6FFFFFF.toInt()
        private const val COLOR_PILL_NIGHT_BG = 0xDD0F172A.toInt()
        private const val COLOR_PILL_DAY_FG = 0xFF0F172A.toInt()
        private const val COLOR_PILL_DAY_STROKE = 0xFF94A3B8.toInt()
        private const val COLOR_PILL_NIGHT_STROKE = 0xFF334155.toInt()
        private const val COLOR_STRIP_DAY = 0xF00F172A.toInt()
        private const val COLOR_STRIP_NIGHT = 0xE60B1120.toInt()
        private const val COLOR_TELEMETRY_ACCENT = 0xFF38BDF8.toInt()
        private const val COLOR_TEXT_MUTED = 0xFFCBD5E1.toInt()

        @Volatile
        private var instance: TftNavigationMapEngine? = null

        fun getInstance(context: Context): TftNavigationMapEngine {
            return instance ?: synchronized(this) {
                instance ?: TftNavigationMapEngine(context.applicationContext).also { instance = it }
            }
        }
    }

    private data class WrappedTwoLines(
        val src: String,
        val line1: String,
        val line2: String
    )

    private val appSettings = AppSettings.getInstance(context)
    private val bleManager = BajajBleManager.getInstance(context)
    private val tileCache = OsmTileCache(context)
    private val placeSearchCache = LruCache<String, List<PlaceSuggestion>>(32)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private val _uiState = MutableStateFlow(
        TftLiveMapUiState(
            zoomLevel = appSettings.tftMapZoom,
            headingUp = appSettings.tftMapHeadingUp
        )
    )
    val uiState: StateFlow<TftLiveMapUiState> = _uiState.asStateFlow()

    @Volatile
    private var activeRoutePlan: ActiveRoutePlan? = null
    @Volatile
    private var lastRouteSnapshot: RouteProgressSnapshot? = null
    @Volatile
    private var pendingRouteTarget: PendingRouteTarget? = null
    @Volatile
    private var lastRerouteAttemptMs = 0L
    @Volatile
    private var ownsBleTbtStream = false
    @Volatile
    private var gpsListening = false
    private var locationThread: HandlerThread? = null
    private var locationHandler: Handler? = null
    @Volatile
    private var arrivalClearJob: Job? = null
    @Volatile
    private var cachedWrappedStreet: WrappedTwoLines? = null

    @Volatile
    private var onMapInvalidated: (() -> Unit)? = null

    private val routePath = Path()
    private val tilePaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
    private val nightTileFilter = ColorMatrixColorFilter(
        ColorMatrix().apply {
            // Desaturate heavily before inverting so parks/water stay calm dark slate instead of purple
            val sat = ColorMatrix().apply { setSaturation(0.25f) }
            val inv = ColorMatrix(
                floatArrayOf(
                    -0.84f, 0f, 0f, 0f, 228f,
                    0f, -0.82f, 0f, 0f, 232f,
                    0f, 0f, -0.76f, 0f, 238f,
                    0f, 0f, 0f, 1f, 0f
                )
            )
            postConcat(sat)
            postConcat(inv)
        }
    )
    private val dayTileFilter = ColorMatrixColorFilter(
        ColorMatrix(
            floatArrayOf(
                0.90f, 0f, 0f, 0f, 12f,
                0f, 0.90f, 0f, 0f, 12f,
                0f, 0f, 0.90f, 0f, 12f,
                0f, 0f, 0f, 1f, 0f
            )
        )
    )
    private val bgPaint = Paint()
    private val gridPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { strokeWidth = 1f }
    private val routeCasingPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
        strokeWidth = 16f
        color = COLOR_ROUTE_CASING_NIGHT
    }
    private val routeFillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
        strokeWidth = 10f
        color = COLOR_ROUTE_FILL_NIGHT
    }
    private val markerHaloPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = COLOR_MARKER_HALO
    }
    private val markerPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = COLOR_ROUTE_FILL_NIGHT
    }
    private val markerBorderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 3f
        color = Color.WHITE
    }
    private val destPinPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = COLOR_DEST_PIN
    }
    private val cardPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val borderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 2f
    }
    private val boldTypeface = Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD)
    private val normalTypeface = Typeface.create(Typeface.SANS_SERIF, Typeface.NORMAL)
    private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        typeface = boldTypeface
    }
    private val subTextPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        typeface = normalTypeface
    }
    private val arrowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
        strokeWidth = 8.5f
    }
    private val rectTmp = RectF()
    private val arrowPath = Path()
    private val bikeCursorPath = Path().apply {
        moveTo(0f, -18f)
        lineTo(13f, 15f)
        lineTo(0f, 8f)
        lineTo(-13f, 15f)
        close()
    }

    @Volatile private var lastGpsFixTimestampMs = 0L
    @Volatile private var lastGpsFixLat = 0.0
    @Volatile private var lastGpsFixLng = 0.0
    @Volatile private var lastGpsFixSpeedMps = 0f
    @Volatile private var lastGpsFixBearingDeg = 0f
    @Volatile private var hasHeadingLock = false
    @Volatile private var headingAnchorLat = 0.0
    @Volatile private var headingAnchorLng = 0.0
    @Volatile private var headingAnchorTimestampMs = 0L

    private val locationListener = object : LocationListener {
        override fun onLocationChanged(location: Location) {
            onNewLocation(location, isSeeded = false)
        }

        @Deprecated("Deprecated in Android API")
        override fun onStatusChanged(provider: String?, status: Int, extras: Bundle?) {}
        override fun onProviderEnabled(provider: String) {}
        override fun onProviderDisabled(provider: String) {}
    }

    fun setInvalidationListener(listener: (() -> Unit)?) {
        onMapInvalidated = listener
    }

    @SuppressLint("MissingPermission")
    fun startLocationTracking() {
        seedFromLastKnownLocation()
        if (gpsListening) return
        val hasFine = ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED
        val hasCoarse = ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_COARSE_LOCATION) == PackageManager.PERMISSION_GRANTED
        if (!hasFine && !hasCoarse) {
            _uiState.update { it.copy(statusMessage = "Grant Location permission for Live Map") }
            return
        }
        val lm = context.getSystemService(Context.LOCATION_SERVICE) as? LocationManager ?: return
        try {
            val thread = locationThread ?: HandlerThread("TftGpsLocationThread").apply { start() }.also {
                locationThread = it
                locationHandler = Handler(it.looper)
            }
            val looper = thread.looper

            val gpsEnabled = hasFine && runCatching { lm.isProviderEnabled(LocationManager.GPS_PROVIDER) }.getOrDefault(false)
            val netEnabled = runCatching { lm.isProviderEnabled(LocationManager.NETWORK_PROVIDER) }.getOrDefault(false)
            val fusedEnabled = Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
                runCatching { lm.isProviderEnabled(LocationManager.FUSED_PROVIDER) }.getOrDefault(false)

            var registeredCount = 0
            if (gpsEnabled) {
                runCatching {
                    lm.requestLocationUpdates(LocationManager.GPS_PROVIDER, 1000L, 2f, locationListener, looper)
                    registeredCount++
                }
            }
            if (netEnabled) {
                runCatching {
                    lm.requestLocationUpdates(LocationManager.NETWORK_PROVIDER, 2500L, 10f, locationListener, looper)
                    registeredCount++
                }
            }
            if (fusedEnabled) {
                runCatching {
                    lm.requestLocationUpdates(LocationManager.FUSED_PROVIDER, 1500L, 4f, locationListener, looper)
                    registeredCount++
                }
            }

            if (registeredCount > 0) {
                gpsListening = true
                Log.i(TAG, "Started lock-proof GPS location tracking on dedicated background HandlerThread")
                DebugLogRepository.maps(
                    "LiveMap",
                    "GPS tracking started (gps=$gpsEnabled, net=$netEnabled, fused=$fusedEnabled)"
                )
            } else {
                gpsListening = false
                locationThread?.quitSafely()
                locationThread = null
                locationHandler = null
                val reason = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P && !lm.isLocationEnabled) {
                    "Phone Location/GPS toggle is OFF"
                } else {
                    "No active GPS/Network location provider (gps=$gpsEnabled, net=$netEnabled, fused=$fusedEnabled)"
                }
                _uiState.update { it.copy(statusMessage = reason) }
                DebugLogRepository.error("LiveMap", "GPS tracking inactive: $reason")
            }
        } catch (e: Exception) {
            Log.w(TAG, "Unable to start GPS updates: ${e.message}")
            DebugLogRepository.error("LiveMap", "Failed to start GPS tracking: ${e.message}")
        }
    }

    fun stopLocationTracking() {
        if (!gpsListening) return
        gpsListening = false
        hasHeadingLock = false
        headingAnchorTimestampMs = 0L
        DebugLogRepository.maps("LiveMap", "GPS tracking stopped")
        val lm = context.getSystemService(Context.LOCATION_SERVICE) as? LocationManager ?: return
        try {
            lm.removeUpdates(locationListener)
        } catch (_: Exception) {
        }
        locationThread?.quitSafely()
        locationThread = null
        locationHandler = null
    }

    @SuppressLint("MissingPermission")
    private fun seedFromLastKnownLocation() {
        val hasFine = ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED
        val hasCoarse = ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_COARSE_LOCATION) == PackageManager.PERMISSION_GRANTED
        if (!hasFine && !hasCoarse) return
        val lm = context.getSystemService(Context.LOCATION_SERVICE) as? LocationManager ?: return
        var best: Location? = null
        for (p in listOf(LocationManager.GPS_PROVIDER, LocationManager.NETWORK_PROVIDER, LocationManager.PASSIVE_PROVIDER)) {
            try {
                val loc = lm.getLastKnownLocation(p) ?: continue
                if (best == null || loc.time > best.time) best = loc
            } catch (_: Exception) {
            }
        }
        if (best != null) {
            onNewLocation(best, isSeeded = true)
        }
    }

    private fun onNewLocation(loc: Location, isSeeded: Boolean = false) {
        val nowElapsedMs = SystemClock.elapsedRealtime()
        val prevSnapshot = _uiState.value
        val headingUpdate = if (isSeeded) {
            headingAnchorLat = loc.latitude
            headingAnchorLng = loc.longitude
            headingAnchorTimestampMs = nowElapsedMs
            hasHeadingLock = false
            ResolvedHeadingUpdate(
                bearingDeg = prevSnapshot.bearingDeg,
                speedKmh = 0f,
                hasHeadingLock = false,
                anchorLat = loc.latitude,
                anchorLng = loc.longitude,
                anchorTimestampMs = nowElapsedMs
            )
        } else {
            TftMapMathAndParser.resolveHeadingUpdate(
                lat = loc.latitude,
                lng = loc.longitude,
                timestampMs = nowElapsedMs,
                hasPrevFix = prevSnapshot.hasGpsFix,
                prevLat = prevSnapshot.lat,
                prevLng = prevSnapshot.lng,
                prevTimestampMs = lastGpsFixTimestampMs,
                prevBearingDeg = prevSnapshot.bearingDeg,
                prevHasHeadingLock = hasHeadingLock,
                hasReportedSpeed = loc.hasSpeed(),
                reportedSpeedMps = if (loc.hasSpeed()) loc.speed else 0f,
                hasReportedBearing = loc.hasBearing(),
                reportedBearingDeg = if (loc.hasBearing()) loc.bearing else 0f,
                anchorLat = headingAnchorLat,
                anchorLng = headingAnchorLng,
                anchorTimestampMs = headingAnchorTimestampMs
            ).also { res ->
                hasHeadingLock = res.hasHeadingLock
                headingAnchorLat = res.anchorLat
                headingAnchorLng = res.anchorLng
                headingAnchorTimestampMs = res.anchorTimestampMs
            }
        }
        val speedKmh = headingUpdate.speedKmh
        _uiState.update { prev ->
            prev.copy(
                hasGpsFix = true,
                lat = loc.latitude,
                lng = loc.longitude,
                previewLat = null,
                previewLng = null,
                bearingDeg = headingUpdate.bearingDeg,
                speedKmh = speedKmh
            )
        }

        lastGpsFixTimestampMs = nowElapsedMs
        lastGpsFixLat = loc.latitude
        lastGpsFixLng = loc.longitude
        lastGpsFixSpeedMps = if (isSeeded) 0f else speedKmh / 3.6f
        lastGpsFixBearingDeg = headingUpdate.bearingDeg
        DebugLogRepository.logRateLimited(
            key = "livemap_gps_fix",
            minIntervalMs = 15_000L,
            category = DebugCategory.MAPS,
            tag = "LiveMap",
            summary = String.format(
                Locale.US,
                "Fix(%s): %.1f km/h • brg=%.0f° • hasBrg=%s • acc=%.0fm",
                loc.provider ?: "?",
                speedKmh,
                lastGpsFixBearingDeg,
                loc.hasBearing(),
                if (loc.hasAccuracy()) loc.accuracy else -1f
            )
        )

        val pending = pendingRouteTarget
        val route = activeRoutePlan
        if (route == null && pending != null) {
            pendingRouteTarget = null
            _uiState.update { it.copy(isLoadingRoute = true, statusMessage = "GPS locked — routing...") }
            scope.launch {
                val computed = startRouteWithResult(
                    origin = GeoPoint(loc.latitude, loc.longitude),
                    dest = pending.destination,
                    label = pending.label
                )
                if (computed == null) {
                    _uiState.update {
                        it.copy(
                            isLoadingRoute = false,
                            statusMessage = "OSRM offline — showing destination pin"
                        )
                    }
                    onMapInvalidated?.invoke()
                }
            }
        } else if (route != null) {
            val snap = TftMapMathAndParser.computeRouteProgress(
                route = route,
                lat = loc.latitude,
                lng = loc.longitude,
                speedMps = if (loc.hasSpeed()) loc.speed else 0f
            )
            lastRouteSnapshot = snap
            _uiState.update {
                it.copy(
                    routeActive = !snap.arrived,
                    remainingDistanceText = TftMapMathAndParser.formatDistanceMeters(snap.remainingTotalMeters),
                    remainingEtaText = TftMapMathAndParser.formatEtaDuration(snap.remainingDurationSeconds),
                    statusMessage = if (snap.arrived) "Arrived at ${route.destinationLabel}" else ""
                )
            }
            pushInternalTbtIfPreferred(snap.nextStep)
            if (snap.arrived) {
                activeRoutePlan = null
                scheduleArrivalClear()
            } else if (snap.offRouteMeters > TftMapMathAndParser.OFF_ROUTE_REROUTE_THRESHOLD_M || snap.isRerouteNeeded) {
                val now = SystemClock.elapsedRealtime()
                if (now - lastRerouteAttemptMs > REROUTE_COOLDOWN_MS) {
                    lastRerouteAttemptMs = now
                    _uiState.update { it.copy(isRerouting = true, statusMessage = "Rerouting...") }
                    onMapInvalidated?.invoke()
                    scope.launch {
                        val newRoute = computeOsrmRoute(GeoPoint(loc.latitude, loc.longitude), route.destination, route.destinationLabel)
                        if (newRoute != null) {
                            val newSnap = TftMapMathAndParser.computeRouteProgress(
                                route = newRoute,
                                lat = loc.latitude,
                                lng = loc.longitude,
                                speedMps = if (loc.hasSpeed()) loc.speed else 0f
                            )
                            lastRouteSnapshot = newSnap
                            pushInternalTbtIfPreferred(newSnap.nextStep)
                            _uiState.update { it.copy(isRerouting = false, statusMessage = "") }
                            onMapInvalidated?.invoke()
                            DebugLogRepository.maps("LiveMap", "Rerouted to ${route.destinationLabel}")
                        } else {
                            _uiState.update { it.copy(isRerouting = false) }
                            onMapInvalidated?.invoke()
                        }
                    }
                }
            }
        }
        onMapInvalidated?.invoke()
    }

    fun triggerManualReroute() {
        val route = activeRoutePlan ?: return
        val currentState = _uiState.value
        if (!currentState.hasGpsFix || !NavigationIntentLauncher.hasValidCoordinates(currentState.lat, currentState.lng)) return
        val now = SystemClock.elapsedRealtime()
        lastRerouteAttemptMs = now
        _uiState.update { it.copy(isRerouting = true, statusMessage = "Rerouting...") }
        onMapInvalidated?.invoke()
        scope.launch {
            val newRoute = computeOsrmRoute(GeoPoint(currentState.lat, currentState.lng), route.destination, route.destinationLabel)
            if (newRoute != null) {
                val newSnap = TftMapMathAndParser.computeRouteProgress(
                    route = newRoute,
                    lat = currentState.lat,
                    lng = currentState.lng,
                    speedMps = 0f
                )
                lastRouteSnapshot = newSnap
                pushInternalTbtIfPreferred(newSnap.nextStep)
                _uiState.update { it.copy(isRerouting = false, statusMessage = "") }
                onMapInvalidated?.invoke()
            } else {
                _uiState.update { it.copy(isRerouting = false) }
                onMapInvalidated?.invoke()
            }
        }
    }

    private fun scheduleArrivalClear() {
        arrivalClearJob?.cancel()
        arrivalClearJob = scope.launch {
            delay(ARRIVAL_CLEAR_DELAY_MS)
            if (activeRoutePlan == null && lastRouteSnapshot?.arrived == true) {
                clearActiveRoute()
            }
        }
    }

    fun hasPendingRoute(): Boolean = pendingRouteTarget != null

    fun hasActiveTbtOwner(): Boolean = ownsBleTbtStream && (activeRoutePlan != null || lastRouteSnapshot != null)

    private fun pushInternalTbtIfPreferred(step: ParsedNavigationStep) {
        if (GoogleMapsNotificationListener.hasActiveExternalNavigation() || bleManager.isSimulationRunning.value) {
            return
        }
        ownsBleTbtStream = true
        bleManager.updateNavigationStep(step)
    }

    fun getCurrentStepForHud(): ParsedNavigationStep? {
        return GoogleMapsNotificationListener.currentNavStep.value ?: lastRouteSnapshot?.nextStep
    }

    fun adjustZoom(delta: Int): Int {
        var nextZoom = 16
        _uiState.update { prev ->
            nextZoom = (prev.zoomLevel + delta).coerceIn(12, 18)
            prev.copy(zoomLevel = nextZoom)
        }
        appSettings.tftMapZoom = nextZoom
        onMapInvalidated?.invoke()
        return nextZoom
    }

    fun toggleHeadingUp(): Boolean {
        var nextHeading = true
        _uiState.update { prev ->
            nextHeading = !prev.headingUp
            prev.copy(headingUp = nextHeading)
        }
        appSettings.tftMapHeadingUp = nextHeading
        onMapInvalidated?.invoke()
        return nextHeading
    }

    fun clearActiveRoute() {
        arrivalClearJob?.cancel()
        arrivalClearJob = null
        pendingRouteTarget = null
        activeRoutePlan = null
        lastRouteSnapshot = null
        _uiState.update {
            it.copy(
                routeActive = false,
                destinationLabel = "",
                previewLat = null,
                previewLng = null,
                remainingDistanceText = "",
                remainingEtaText = "",
                isLoadingRoute = false,
                statusMessage = ""
            )
        }
        if (ownsBleTbtStream && !GoogleMapsNotificationListener.hasActiveExternalNavigation()) {
            ownsBleTbtStream = false
            bleManager.stopNavigation()
        }
        BikeBleForegroundService.stopForLocationNavigation(context)
        val wifiMgr = TftWifiMirrorManager.getInstance(context)
        if (wifiMgr.mirrorState.value.status == TftMirrorStatus.IDLE) {
            stopLocationTracking()
        }
        onMapInvalidated?.invoke()
    }

    /**
     * Resolves exact destination coordinates immediately without text geocoding, computes an OSRM
     * route using current or cached GPS origin, and starts Open TFT Map navigation + BLE TBT.
     */
    fun startRouteToExactCoordinates(
        lat: Double,
        lng: Double,
        label: String,
        onResult: ((Boolean, String) -> Unit)? = null
    ) {
        if (!NavigationIntentLauncher.hasValidCoordinates(lat, lng)) {
            onResult?.invoke(false, "Invalid destination coordinates")
            return
        }
        val cleanLabel = label.trim().ifBlank { String.format(Locale.US, "%.4f, %.4f", lat, lng) }.take(48)
        arrivalClearJob?.cancel()
        arrivalClearJob = null
        pendingRouteTarget = null
        startLocationTracking()
        _uiState.update {
            it.copy(
                isLoadingRoute = true,
                destinationLabel = cleanLabel,
                statusMessage = "Calculating route to $cleanLabel..."
            )
        }
        onMapInvalidated?.invoke()
        scope.launch {
            launchRouteToResolvedCoordinates(lat, lng, cleanLabel, onResult)
        }
    }

    /**
     * Fast place search combining instant saved/recent matches with GPS-biased Photon + Nominatim
     * autocomplete. Safe to invoke on every debounced keystroke inside the Navigation Hub.
     */
    suspend fun searchPlaces(
        rawQuery: String,
        savedPlaces: List<PlaceSuggestion> = emptyList(),
        recents: List<RecentDestination> = emptyList(),
        limit: Int = 7
    ): List<PlaceSuggestion> = withContext(Dispatchers.IO) {
        val q = rawQuery.trim()
        val origin = getOriginCoordinatesFallback()
        val originLat = origin?.first
        val originLng = origin?.second

        val localMatches = ArrayList<PlaceSuggestion>()
        for (saved in savedPlaces) {
            if (q.isBlank() ||
                saved.title.contains(q, ignoreCase = true) ||
                saved.subtitle.contains(q, ignoreCase = true)
            ) {
                val dist = if (originLat != null && originLng != null) {
                    TftMapMathAndParser.haversineMeters(originLat, originLng, saved.lat, saved.lng)
                } else null
                localMatches.add(saved.copy(distanceMeters = dist, source = "saved"))
            }
        }
        for (rec in recents) {
            if (!NavigationIntentLauncher.hasValidCoordinates(rec.lat, rec.lng)) continue
            if (q.isNotBlank() && !rec.name.contains(q, ignoreCase = true)) continue
            val dupSaved = localMatches.any {
                it.title.equals(rec.name, ignoreCase = true) &&
                    TftMapMathAndParser.haversineMeters(it.lat, it.lng, rec.lat, rec.lng) < 80.0
            }
            if (!dupSaved) {
                val dist = if (originLat != null && originLng != null) {
                    TftMapMathAndParser.haversineMeters(originLat, originLng, rec.lat, rec.lng)
                } else null
                localMatches.add(
                    PlaceSuggestion(
                        title = rec.name,
                        subtitle = "Recent trip",
                        lat = rec.lat,
                        lng = rec.lng,
                        distanceMeters = dist,
                        source = "recent"
                    )
                )
            }
        }

        if (q.length < 2) {
            return@withContext localMatches.take(limit)
        }

        val cacheKey = "${q.lowercase(Locale.ROOT)}|${originLat?.let { "%.2f".format(Locale.US, it) } ?: ""}|${originLng?.let { "%.2f".format(Locale.US, it) } ?: ""}"
        val remoteMatches = placeSearchCache.get(cacheKey) ?: run {
            val fetched = queryRemotePlaces(q, originLat, originLng, limit)
            if (fetched.isNotEmpty()) {
                placeSearchCache.put(cacheKey, fetched)
            }
            fetched
        }

        val combined = ArrayList<PlaceSuggestion>(localMatches.size + remoteMatches.size)
        combined.addAll(localMatches)
        for (item in remoteMatches) {
            val dup = combined.any { existing ->
                existing.title.equals(item.title, ignoreCase = true) &&
                    TftMapMathAndParser.haversineMeters(existing.lat, existing.lng, item.lat, item.lng) < 80.0
            }
            if (!dup) {
                combined.add(item)
                if (combined.size >= limit) break
            }
        }
        combined
    }

    private fun queryRemotePlaces(
        query: String,
        originLat: Double?,
        originLng: Double?,
        limit: Int
    ): List<PlaceSuggestion> {
        val encoded = URLEncoder.encode(query, "UTF-8")
        val bias = if (originLat != null && originLng != null &&
            NavigationIntentLauncher.hasValidCoordinates(originLat, originLng)
        ) {
            String.format(Locale.US, "&lat=%.5f&lon=%.5f", originLat, originLng)
        } else {
            ""
        }

        val photonUrl = "https://photon.komoot.io/api/?q=$encoded&limit=$limit$bias"
        CellularNetworkHttp.getText(context, photonUrl, connectTimeoutMs = 3000, readTimeoutMs = 4000)?.let { raw ->
            val parsed = TftMapMathAndParser.parsePhotonSearchResults(raw, originLat, originLng, limit)
            if (parsed.isNotEmpty()) return parsed
        }

        val nominatimUrl = "https://nominatim.openstreetmap.org/search?q=$encoded&format=jsonv2&addressdetails=1&limit=${limit.coerceAtMost(6)}"
        CellularNetworkHttp.getText(context, nominatimUrl, connectTimeoutMs = 3500, readTimeoutMs = 4500)?.let { raw ->
            val parsed = TftMapMathAndParser.parseNominatimSearchResults(raw, originLat, originLng, limit)
            if (parsed.isNotEmpty()) return parsed
        }
        return emptyList()
    }

    private fun getOriginCoordinatesFallback(): Pair<Double, Double>? {
        val currentState = _uiState.value
        if (currentState.hasGpsFix && NavigationIntentLauncher.hasValidCoordinates(currentState.lat, currentState.lng)) {
            return currentState.lat to currentState.lng
        }
        val fine = ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED
        val coarse = ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_COARSE_LOCATION) == PackageManager.PERMISSION_GRANTED
        if (!fine && !coarse) return null
        val lm = context.getSystemService(Context.LOCATION_SERVICE) as? LocationManager ?: return null
        var best: Location? = null
        for (provider in listOf(LocationManager.GPS_PROVIDER, LocationManager.NETWORK_PROVIDER, LocationManager.PASSIVE_PROVIDER)) {
            val cand = try {
                lm.getLastKnownLocation(provider)
            } catch (_: SecurityException) {
                null
            } catch (_: Exception) {
                null
            } ?: continue
            if (!NavigationIntentLauncher.hasValidCoordinates(cand.latitude, cand.longitude)) continue
            if (best == null || cand.time > best.time) {
                best = cand
            }
        }
        return best?.let { it.latitude to it.longitude }
    }

    /**
     * Resolves a shared Google Maps URL, `geo:` URI, coordinate pair, or address query over
     * Cellular data and computes an OSRM route + offline-safe Live Map + BLE Turn-by-Turn stream.
     */
    fun startRouteFromInput(rawInput: String, onResult: ((Boolean, String) -> Unit)? = null) {
        val initial = TftMapMathAndParser.parseSharedMapInput(rawInput)
        if (initial == null) {
            onResult?.invoke(false, "Could not parse destination")
            return
        }
        arrivalClearJob?.cancel()
        arrivalClearJob = null
        pendingRouteTarget = null
        startLocationTracking()
        _uiState.update {
            it.copy(
                isLoadingRoute = true,
                destinationLabel = initial.label,
                statusMessage = "Resolving destination..."
            )
        }
        onMapInvalidated?.invoke()

        scope.launch {
            try {
                var target = initial
                val shortUrl = target.urlToResolve
                if (!shortUrl.isNullOrBlank()) {
                    val resolvedUrl = CellularNetworkHttp.resolveFinalUrl(context, shortUrl)
                    val parsedResolved = TftMapMathAndParser.parseGoogleMapsUrl(resolvedUrl)
                    if (parsedResolved != null) {
                        target = if (target.label != "Shared Pin" && parsedResolved.label == "Destination") {
                            parsedResolved.copy(label = target.label)
                        } else {
                            parsedResolved
                        }
                    }
                }

                var destLat = target.lat
                var destLng = target.lng
                var destLabel = target.label
                val targetQuery = target.query
                if ((destLat == null || destLng == null) && !targetQuery.isNullOrBlank()) {
                    val geo = geocodeQuery(targetQuery)
                    if (geo != null) {
                        destLat = geo.first
                        destLng = geo.second
                        if (destLabel.isBlank()) destLabel = targetQuery.take(40)
                    }
                }

                if (destLat == null || destLng == null || !NavigationIntentLauncher.hasValidCoordinates(destLat, destLng)) {
                    _uiState.update {
                        it.copy(
                            isLoadingRoute = false,
                            statusMessage = "Location not found — check mobile data"
                        )
                    }
                    onMapInvalidated?.invoke()
                    onResult?.invoke(false, "Could not find coordinates for \"$destLabel\"")
                    return@launch
                }

                launchRouteToResolvedCoordinates(destLat, destLng, destLabel, onResult)
            } catch (e: Exception) {
                Log.w(TAG, "Route resolution failed: ${e.message}")
                _uiState.update {
                    it.copy(
                        isLoadingRoute = false,
                        statusMessage = "Route lookup error"
                    )
                }
                onMapInvalidated?.invoke()
                onResult?.invoke(false, "Route lookup failed: ${e.message}")
            }
        }
    }

    private fun launchRouteToResolvedCoordinates(
        destLat: Double,
        destLng: Double,
        destLabel: String,
        onResult: ((Boolean, String) -> Unit)?
    ) {
        try {
            appSettings.navV2RecentDestsJson = TftMapMathAndParser.appendRecentDest(
                appSettings.navV2RecentDestsJson,
                RecentDestination(destLabel, destLat, destLng)
            )
        } catch (_: Exception) {
        }

        val originCoords = getOriginCoordinatesFallback()
        if (originCoords == null) {
            pendingRouteTarget = PendingRouteTarget(GeoPoint(destLat, destLng), destLabel)
            _uiState.update {
                it.copy(
                    isLoadingRoute = false,
                    destinationLabel = destLabel,
                    previewLat = destLat,
                    previewLng = destLng,
                    statusMessage = "Waiting for GPS lock ($destLabel)"
                )
            }
            onMapInvalidated?.invoke()
            onResult?.invoke(true, "Waiting for GPS lock; route queued for $destLabel")
            return
        }

        val snap = startRouteWithResult(
            origin = GeoPoint(originCoords.first, originCoords.second),
            dest = GeoPoint(destLat, destLng),
            label = destLabel
        )
        if (snap != null) {
            onResult?.invoke(true, "TFT Map Route started: $destLabel (${TftMapMathAndParser.formatDistanceMeters(snap.remainingTotalMeters)})")
        } else {
            _uiState.update {
                it.copy(
                    isLoadingRoute = false,
                    statusMessage = "OSRM offline — showing destination pin"
                )
            }
            onMapInvalidated?.invoke()
            onResult?.invoke(false, "Could not fetch route (check mobile data)")
        }
    }

    private fun startRouteWithResult(
        origin: GeoPoint,
        dest: GeoPoint,
        label: String
    ): RouteProgressSnapshot? {
        val route = computeOsrmRoute(origin, dest, label) ?: return null
        val snap = TftMapMathAndParser.computeRouteProgress(route, origin.lat, origin.lng, 0f)
        lastRouteSnapshot = snap
        pushInternalTbtIfPreferred(snap.nextStep)
        DebugLogRepository.logRateLimited(
            key = "osrm_route_ok",
            minIntervalMs = 2000L,
            category = DebugCategory.MAPS,
            tag = "LiveMap",
            summary = "Route ready -> $label (${TftMapMathAndParser.formatDistanceMeters(snap.remainingTotalMeters)})"
        )
        return snap
    }

    private fun computeOsrmRoute(origin: GeoPoint, dest: GeoPoint, label: String): ActiveRoutePlan? {
        val servers = listOf(
            "https://router.project-osrm.org",
            "https://routing.openstreetmap.de/routed-car"
        )
        for (server in servers) {
            val url = String.format(
                Locale.US,
                "$server/route/v1/driving/%.6f,%.6f;%.6f,%.6f?overview=full&geometries=polyline6&steps=true",
                origin.lng, origin.lat, dest.lng, dest.lat
            )
            val raw = CellularNetworkHttp.getText(context, url, connectTimeoutMs = 4500, readTimeoutMs = 6000)
            if (raw != null) {
                val route = TftMapMathAndParser.parseOsrmRouteResponse(raw, label, origin, dest)
                if (route != null) {
                    arrivalClearJob?.cancel()
                    arrivalClearJob = null
                    activeRoutePlan = route
                    _uiState.update {
                        it.copy(
                            routeActive = true,
                            isLoadingRoute = false,
                            destinationLabel = label,
                            previewLat = null,
                            previewLng = null,
                            remainingDistanceText = TftMapMathAndParser.formatDistanceMeters(route.totalDistanceMeters.roundToInt()),
                            remainingEtaText = TftMapMathAndParser.formatEtaDuration(route.totalDurationSeconds.roundToInt()),
                            statusMessage = ""
                        )
                    }
                    onMapInvalidated?.invoke()
                    return route
                }
            }
        }
        return null
    }

    private fun geocodeQuery(query: String): Pair<Double, Double>? {
        val origin = getOriginCoordinatesFallback()
        val remote = queryRemotePlaces(query.trim(), origin?.first, origin?.second, limit = 1)
        if (remote.isNotEmpty()) {
            return remote[0].lat to remote[0].lng
        }
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) {
            try {
                @Suppress("DEPRECATION")
                val list = Geocoder(context, Locale.getDefault()).getFromLocationName(query.trim(), 1)
                val first = list?.firstOrNull()
                if (first != null && NavigationIntentLauncher.hasValidCoordinates(first.latitude, first.longitude)) {
                    return first.latitude to first.longitude
                }
            } catch (_: Exception) {
            }
        }
        return null
    }

    /**
     * Renders the full-bleed `800×480` landscape Maps-only framebuffer directly onto [canvas]
     * without requiring `MediaProjection` or phone screen-on state.
     */
    fun renderMapFrame(
        canvas: Canvas,
        width: Int,
        height: Int,
        daylightMode: Boolean,
        isStationary: Boolean,
        batteryPct: Int,
        clockText: String,
        activeNavStep: ParsedNavigationStep?,
        incomingCaller: String?,
        whatsAppSender: String?,
        toastBanner: String?
    ) {
        val w = width.toFloat()
        val h = height.toFloat()
        bgPaint.color = COLOR_BG_DARK
        canvas.drawRect(0f, 0f, w, h, bgPaint)

        val state = _uiState.value
        val step = activeNavStep ?: lastRouteSnapshot?.nextStep
        val zoom = state.zoomLevel.coerceIn(12, 18)

        // Keep map cursor centered in the open corridor between top-left turn card and right rail
        // Anchor safely above NS400Z speedometer shroud (which starts at x>=412, y>=274)
        val anchorX = if (step != null) 530f else 400f
        val anchorY = if (state.headingUp) 175f else 185f

        val now = SystemClock.elapsedRealtime()
        val dtSec = ((now - lastGpsFixTimestampMs) / 1000f).coerceIn(0f, 1.2f)
        val extrapolatedLat: Double
        val extrapolatedLng: Double
        if (state.hasGpsFix && lastGpsFixSpeedMps >= 1.5f && dtSec in 0.04f..1.2f) {
            val distM = (lastGpsFixSpeedMps * dtSec).toDouble()
            val radBearing = Math.toRadians(lastGpsFixBearingDeg.toDouble())
            val deltaLat = (distM * Math.cos(radBearing)) / 111320.0
            val deltaLng = (distM * Math.sin(radBearing)) / (111320.0 * Math.cos(Math.toRadians(lastGpsFixLat)))
            extrapolatedLat = lastGpsFixLat + deltaLat
            extrapolatedLng = lastGpsFixLng + deltaLng
        } else {
            extrapolatedLat = state.lat
            extrapolatedLng = state.lng
        }
        val camLat = if (state.hasGpsFix) extrapolatedLat else (state.previewLat ?: state.lat)
        val camLng = if (state.hasGpsFix) extrapolatedLng else (state.previewLng ?: state.lng)

        canvas.save()
        // Map tiles span the full 800x480 canvas so the cluster's hardware gauges sit seamlessly on top
        bgPaint.color = if (daylightMode) COLOR_BG_DAYLIGHT else COLOR_MAP_NIGHT_BG
        canvas.drawRect(0f, 0f, w, h, bgPaint)
        if (state.hasGpsFix || (state.previewLat != null && state.previewLng != null)) {
            drawMapTilesAndRoute(
                canvas = canvas,
                w = w,
                h = h,
                anchorX = anchorX,
                anchorY = anchorY,
                centerLat = camLat,
                centerLng = camLng,
                bearingDeg = if (state.headingUp) state.bearingDeg else 0f,
                cursorBearingDeg = state.bearingDeg,
                zoom = zoom,
                darkMode = !daylightMode
            )
        } else {
            drawGridFallback(canvas, anchorX, anchorY, daylightMode)
        }
        canvas.restore()

        // Top-Left compact Turn-by-Turn overlay card inside NS400Z safe zone (y >= 68)
        if (step != null) {
            drawTbtCornerCard(canvas, step, daylightMode)
        } else if (state.statusMessage.isNotBlank()) {
            drawStatusPill(canvas, state.statusMessage, daylightMode)
        }

        // Top-Right Call / SMS / WhatsApp alert pill below OEM bar (y >= 68)
        if (!incomingCaller.isNullOrBlank()) {
            drawTopRightAlertPill(canvas, "CALL: $incomingCaller", COLOR_ALERT_CALL)
        } else if (!whatsAppSender.isNullOrBlank()) {
            val isSms = whatsAppSender.startsWith("SMS:", ignoreCase = true)
            val label = if (isSms || whatsAppSender.startsWith("WA:", ignoreCase = true)) {
                whatsAppSender
            } else {
                "WA: $whatsAppSender"
            }
            val badgeColor = if (isSms) COLOR_ALERT_SMS else COLOR_ALERT_WA
            drawTopRightAlertPill(canvas, label, badgeColor)
        }

        // Right-side map control pills (+ / - / HDG) strictly above y=322 speedometer
        drawRightMapControls(canvas, daylightMode, state.headingUp)

        // Compact lower-left telemetry strip inside pocket (x=34..412, y=326..376)
        drawBottomTelemetryStrip(canvas, daylightMode, state, clockText, batteryPct, isStationary)

        if (!toastBanner.isNullOrBlank()) {
            rectTmp.set(220f, 68f, 580f, 100f)
            cardPaint.color = COLOR_TOAST_BG
            canvas.drawRoundRect(rectTmp, 14f, 14f, cardPaint)
            textPaint.color = Color.WHITE
            textPaint.textSize = 14f
            textPaint.textAlign = Paint.Align.CENTER
            canvas.drawText(toastBanner.take(36), rectTmp.centerX(), rectTmp.centerY() + 5f, textPaint)
            textPaint.textAlign = Paint.Align.LEFT
        }
    }

    private fun drawMapTilesAndRoute(
        canvas: Canvas,
        w: Float,
        h: Float,
        anchorX: Float,
        anchorY: Float,
        centerLat: Double,
        centerLng: Double,
        bearingDeg: Float,
        cursorBearingDeg: Float,
        zoom: Int,
        darkMode: Boolean
    ) {
        val worldScale = 256.0 * (1 shl zoom.coerceIn(1, 20))
        val centerWx = TftMapMathAndParser.lngToNormX(centerLng) * worldScale
        val centerWy = TftMapMathAndParser.latToNormY(centerLat) * worldScale
        canvas.save()
        canvas.translate(anchorX, anchorY)
        if (bearingDeg != 0f) {
            canvas.rotate(-bearingDeg)
        }

        // When rotated, cover bounding radius diagonal so corners never show un-tiled holes.
        // When North-up (no rotation), use tight bounds saving ~40% off-screen tile fetches.
        val halfDiag = if (bearingDeg != 0f) {
            sqrt((w * w + h * h).toDouble()).toFloat() * 0.65f
        } else {
            max(w, h) * 0.55f
        }
        val minWx = centerWx - halfDiag
        val maxWx = centerWx + halfDiag
        val minWy = centerWy - halfDiag
        val maxWy = centerWy + halfDiag

        val minTx = floor(minWx / 256.0).toInt()
        val maxTx = floor(maxWx / 256.0).toInt()
        val minTy = floor(minWy / 256.0).toInt()
        val maxTy = floor(maxWy / 256.0).toInt()

        tilePaint.colorFilter = if (darkMode) nightTileFilter else dayTileFilter
        var anyTileMissing = false
        for (ty in minTy..maxTy) {
            for (tx in minTx..maxTx) {
                val bmp = tileCache.getOrRequestTile(zoom, tx, ty) {
                    onMapInvalidated?.invoke()
                }
                val dx = (tx * 256.0 - centerWx).toFloat()
                val dy = (ty * 256.0 - centerWy).toFloat()
                if (bmp != null && !bmp.isRecycled) {
                    canvas.drawBitmap(bmp, dx, dy, tilePaint)
                } else {
                    anyTileMissing = true
                }
            }
        }
        if (anyTileMissing) {
            gridPaint.color = if (darkMode) COLOR_GRID_DARK else COLOR_GRID_LIGHT
            var gx = floor(minWx / 64.0) * 64.0
            while (gx <= maxWx) {
                val sx = (gx - centerWx).toFloat()
                canvas.drawLine(sx, -halfDiag, sx, halfDiag, gridPaint)
                gx += 64.0
            }
            var gy = floor(minWy / 64.0) * 64.0
            while (gy <= maxWy) {
                val sy = (gy - centerWy).toFloat()
                canvas.drawLine(-halfDiag, sy, halfDiag, sy, gridPaint)
                gy += 64.0
            }
        }

        // Draw active OSRM route polyline using precomputed normalized Mercator coordinates
        val route = activeRoutePlan
        if (route != null && route.normMercatorX.size >= 2) {
            routePath.reset()
            val normX = route.normMercatorX
            val normY = route.normMercatorY
            for (i in normX.indices) {
                val sx = (normX[i] * worldScale - centerWx).toFloat()
                val sy = (normY[i] * worldScale - centerWy).toFloat()
                if (i == 0) {
                    routePath.moveTo(sx, sy)
                } else {
                    routePath.lineTo(sx, sy)
                }
            }
            routeCasingPaint.color = if (darkMode) COLOR_ROUTE_CASING_NIGHT else COLOR_ROUTE_CASING_DAY
            routeFillPaint.color = if (darkMode) COLOR_ROUTE_FILL_NIGHT else COLOR_ROUTE_FILL_DAY
            canvas.drawPath(routePath, routeCasingPaint)
            canvas.drawPath(routePath, routeFillPaint)

            val dsx = (route.destNormX * worldScale - centerWx).toFloat()
            val dsy = (route.destNormY * worldScale - centerWy).toFloat()
            canvas.drawCircle(dsx, dsy, 11f, markerBorderPaint)
            canvas.drawCircle(dsx, dsy, 9f, destPinPaint)
        } else {
            pendingRouteTarget?.destination?.let { dest ->
                val dsx = (TftMapMathAndParser.lngToNormX(dest.lng) * worldScale - centerWx).toFloat()
                val dsy = (TftMapMathAndParser.latToNormY(dest.lat) * worldScale - centerWy).toFloat()
                canvas.drawCircle(dsx, dsy, 11f, markerBorderPaint)
                canvas.drawCircle(dsx, dsy, 9f, destPinPaint)
            }
        }

        // Rotate bike cursor back to actual heading relative to map
        canvas.save()
        if (bearingDeg == 0f) {
            canvas.rotate(cursorBearingDeg)
        }
        canvas.drawCircle(0f, 0f, 20f, markerHaloPaint)
        canvas.drawPath(bikeCursorPath, markerPaint)
        canvas.drawPath(bikeCursorPath, markerBorderPaint)
        canvas.restore()

        canvas.restore()
    }

    private fun drawGridFallback(canvas: Canvas, anchorX: Float, anchorY: Float, daylight: Boolean) {
        gridPaint.color = if (daylight) COLOR_FALLBACK_GRID_DAY else COLOR_FALLBACK_GRID_NIGHT
        var x = 0
        while (x <= 800) {
            canvas.drawLine(x.toFloat(), 0f, x.toFloat(), 480f, gridPaint)
            x += 40
        }
        var y = 0
        while (y <= 480) {
            canvas.drawLine(0f, y.toFloat(), 800f, y.toFloat(), gridPaint)
            y += 40
        }
        canvas.drawCircle(anchorX, anchorY, 18f, markerHaloPaint)
        canvas.drawCircle(anchorX, anchorY, 8f, markerPaint)
    }

    private fun drawTbtCornerCard(canvas: Canvas, step: ParsedNavigationStep, daylight: Boolean) {
        val isRerouting = _uiState.value.isRerouting
        rectTmp.set(36f, 70f, 360f, 204f)
        cardPaint.color = if (daylight) COLOR_CARD_DAY else COLOR_CARD_NIGHT
        val isImminentTurn = step.distanceMeters in 1..100
        borderPaint.color = when {
            isRerouting -> COLOR_BORDER_REROUTING
            isImminentTurn -> COLOR_BORDER_IMMINENT
            else -> COLOR_BORDER_NORMAL
        }
        borderPaint.strokeWidth = if (isImminentTurn || isRerouting) 3.5f else 2f
        canvas.drawRoundRect(rectTmp, 18f, 18f, cardPaint)
        canvas.drawRoundRect(rectTmp, 18f, 18f, borderPaint)

        // Turn arrow badge on left in crisp white (or amber when rerouting)
        drawManeuverVector(canvas, if (isRerouting) Maneuver.STRAIGHT else step.maneuver, 76f, 126f, 28f, if (isRerouting) COLOR_BORDER_REROUTING else Color.WHITE, step.roundaboutExit)

        val hasTwoStreetLines: Boolean
        if (isRerouting) {
            hasTwoStreetLines = false
            textPaint.color = COLOR_BORDER_REROUTING
            textPaint.textSize = 28f
            textPaint.typeface = boldTypeface
            canvas.drawText("REROUTING...", 122f, 114f, textPaint)

            subTextPaint.color = COLOR_SUBTEXT_LIGHT
            subTextPaint.textSize = 18f
            subTextPaint.typeface = boldTypeface
            canvas.drawText("Recalculating path...", 122f, 142f, subTextPaint)
        } else {
            val distStr = when {
                step.distanceMeters > 0 -> TftMapMathAndParser.formatDistanceMeters(step.distanceMeters)
                step.rawDistanceText.isNotBlank() && step.rawDistanceText != "0 m" && step.rawDistanceText != "0m" -> step.rawDistanceText
                step.maneuver == Maneuver.DESTINATION_REACHED -> "ARRIVED"
                step.totalDistanceMeters > 0 -> TftMapMathAndParser.formatDistanceMeters(step.totalDistanceMeters)
                else -> "NOW"
            }
            textPaint.color = Color.WHITE
            textPaint.textSize = if (distStr.length > 8) 28f else 40f
            textPaint.typeface = boldTypeface
            canvas.drawText(distStr, 122f, 114f, textPaint)

            subTextPaint.color = COLOR_SUBTEXT_LIGHT
            subTextPaint.textSize = 20f
            subTextPaint.typeface = boldTypeface
            val street = step.streetName.ifBlank { step.maneuver.description }
            val wrapped = getWrappedStreetLines(street, 224f, subTextPaint)
            hasTwoStreetLines = wrapped.line2.isNotEmpty()
            canvas.drawText(wrapped.line1, 122f, 142f, subTextPaint)
            if (hasTwoStreetLines) {
                canvas.drawText(wrapped.line2, 122f, 166f, subTextPaint)
            }
        }

        // ETA badge at the bottom of the card
        val etaBadge = if (isRerouting) {
            "Updating ETA..."
        } else if (step.etaHour > 0) {
            val ampm = if (step.etaIsAm) "AM" else "PM"
            String.format(Locale.US, "ETA %d:%02d %s", step.etaHour, step.etaMinute, ampm)
        } else {
            lastRouteSnapshot?.let { TftMapMathAndParser.formatEtaDuration(it.remainingDurationSeconds) }
                ?: "Active Navigation"
        }
        textPaint.color = if (isRerouting) COLOR_BORDER_REROUTING else COLOR_TEXT_ACCENT
        textPaint.textSize = 16f
        textPaint.typeface = boldTypeface
        val etaY = if (hasTwoStreetLines) 192f else 174f
        canvas.drawText(etaBadge, 48f, etaY, textPaint)
        textPaint.typeface = normalTypeface
    }

    private fun drawStatusPill(canvas: Canvas, message: String, daylight: Boolean) {
        rectTmp.set(38f, 68f, 360f, 108f)
        cardPaint.color = if (daylight) COLOR_STATUS_DAY else COLOR_STATUS_NIGHT
        borderPaint.color = COLOR_STATUS_BORDER
        canvas.drawRoundRect(rectTmp, 12f, 12f, cardPaint)
        canvas.drawRoundRect(rectTmp, 12f, 12f, borderPaint)
        textPaint.color = Color.WHITE
        textPaint.textSize = 14f
        canvas.drawText(message.take(34), 50f, 94f, textPaint)
    }

    private fun drawTopRightAlertPill(canvas: Canvas, label: String, colorInt: Int) {
        rectTmp.set(464f, 68f, 784f, 108f)
        cardPaint.color = colorInt
        canvas.drawRoundRect(rectTmp, 12f, 12f, cardPaint)
        textPaint.color = Color.WHITE
        textPaint.textSize = 16f
        canvas.drawText(label.take(28), 478f, 94f, textPaint)
    }

    private fun drawRightMapControls(
        canvas: Canvas,
        daylight: Boolean,
        headingUp: Boolean
    ) {
        val pillBg = if (daylight) COLOR_PILL_DAY_BG else COLOR_PILL_NIGHT_BG
        val pillFg = if (daylight) COLOR_PILL_DAY_FG else Color.WHITE
        val pillStroke = if (daylight) COLOR_PILL_DAY_STROKE else COLOR_PILL_NIGHT_STROKE

        val btnLabels = if (headingUp) CONTROLS_HDG else CONTROLS_NORTH
        val rightEdge = TftWifiProtocol.NS400Z_SAFE_RIGHT.toFloat()
        val btnWidth = 66f
        val btnHeight = 54f
        val gap = 18f
        val startTop = 104f

        for (i in btnLabels.indices) {
            val top = startTop + i * (btnHeight + gap)
            rectTmp.set(rightEdge - btnWidth, top, rightEdge, top + btnHeight)
            cardPaint.color = pillBg
            borderPaint.color = pillStroke
            canvas.drawRoundRect(rectTmp, 14f, 14f, cardPaint)
            canvas.drawRoundRect(rectTmp, 14f, 14f, borderPaint)
            textPaint.color = pillFg
            textPaint.textSize = if (i == 2) 15f else 26f
            textPaint.textAlign = Paint.Align.CENTER
            canvas.drawText(btnLabels[i], rectTmp.centerX(), rectTmp.centerY() + (if (i == 2) 5f else 8f), textPaint)
        }
        textPaint.textAlign = Paint.Align.LEFT
    }

    private fun drawBottomTelemetryStrip(
        canvas: Canvas,
        daylight: Boolean,
        state: TftLiveMapUiState,
        clockText: String,
        batteryPct: Int,
        isStationary: Boolean
    ) {
        val left = TftWifiProtocol.NS400Z_POCKET_LEFT.toFloat()
        val top = TftWifiProtocol.NS400Z_POCKET_TOP.toFloat()
        val right = TftWifiProtocol.NS400Z_POCKET_RIGHT.toFloat()
        val bottom = TftWifiProtocol.NS400Z_POCKET_BOTTOM.toFloat()
        rectTmp.set(left, top, right, bottom)
        cardPaint.color = if (daylight) COLOR_STRIP_DAY else COLOR_STRIP_NIGHT
        borderPaint.color = COLOR_PILL_NIGHT_STROKE
        canvas.drawRoundRect(rectTmp, 12f, 12f, cardPaint)
        canvas.drawRoundRect(rectTmp, 12f, 12f, borderPaint)

        // Left section: Nav trip metrics or active map status
        val navTripLabel = when {
            state.routeActive && state.destinationLabel.isNotBlank() -> {
                val rem = state.remainingDistanceText.ifBlank { "--" }
                val eta = state.remainingEtaText.ifBlank { "--" }
                "$rem • $eta"
            }
            state.hasGpsFix -> {
                val spd = state.speedKmh.roundToInt()
                "Z${state.zoomLevel} • $spd km/h"
            }
            else -> "GPS SEARCH"
        }
        textPaint.color = COLOR_TELEMETRY_ACCENT
        textPaint.textSize = 16f
        textPaint.typeface = boldTypeface
        canvas.drawText(navTripLabel, left + 14f, bottom - 17f, textPaint)

        // Right section: Vehicle & system status
        textPaint.color = COLOR_TEXT_MUTED
        textPaint.textSize = 14f
        textPaint.typeface = normalTypeface
        textPaint.textAlign = Paint.Align.RIGHT
        val parkLabel = if (isStationary) "PARK" else "RIDE"
        canvas.drawText("$parkLabel • ${batteryPct}% • $clockText", right - 14f, bottom - 17f, textPaint)
        textPaint.textAlign = Paint.Align.LEFT
    }

    private fun drawManeuverVector(
        canvas: Canvas,
        maneuver: Maneuver,
        cx: Float,
        cy: Float,
        r: Float,
        color: Int,
        exitNumber: Int = 0
    ) {
        TftManeuverVectorDrawer.draw(
            canvas = canvas,
            maneuver = maneuver,
            cx = cx,
            cy = cy,
            s = r * 0.8f,
            strokePaint = arrowPaint,
            fillPaint = cardPaint,
            path = arrowPath,
            arcRect = rectTmp,
            primaryColor = color,
            secondaryColor = Color.WHITE,
            exitNumber = exitNumber,
            textPaint = textPaint
        )
    }

    private fun getWrappedStreetLines(text: String, maxWidthPx: Float, paint: Paint): WrappedTwoLines {
        cachedWrappedStreet?.let { cached ->
            if (cached.src == text) return cached
        }
        val clean = text.trim()
        if (clean.isEmpty() || paint.measureText(clean) <= maxWidthPx) {
            val res = WrappedTwoLines(text, clean, "")
            cachedWrappedStreet = res
            return res
        }
        val words = clean.split(' ')
        val line1 = StringBuilder()
        val line2 = StringBuilder()
        var inLine1 = true
        for (w in words) {
            if (w.isEmpty()) continue
            if (inLine1) {
                val candidate = if (line1.isEmpty()) w else "$line1 $w"
                if (paint.measureText(candidate) <= maxWidthPx) {
                    line1.append(if (line1.isEmpty()) "" else " ").append(w)
                } else if (line1.isEmpty()) {
                    val avail = (maxWidthPx - paint.measureText("…")).coerceAtLeast(0f)
                    val count = paint.breakText(w, true, avail, null).coerceAtLeast(0)
                    line1.append(w.substring(0, count)).append("…")
                    inLine1 = false
                } else {
                    inLine1 = false
                    line2.append(w)
                }
            } else {
                val candidate = if (line2.isEmpty()) w else "$line2 $w"
                if (paint.measureText("$candidate…") <= maxWidthPx) {
                    line2.append(if (line2.isEmpty()) "" else " ").append(w)
                } else {
                    val avail = (maxWidthPx - paint.measureText("…")).coerceAtLeast(0f)
                    val currentLine2 = line2.toString()
                    val remAvail = (avail - paint.measureText(if (currentLine2.isEmpty()) "" else "$currentLine2 ")).coerceAtLeast(0f)
                    if (remAvail > 10f) {
                        val count = paint.breakText(w, true, remAvail, null).coerceAtLeast(0)
                        if (count > 0) line2.append(if (currentLine2.isEmpty()) "" else " ").append(w.substring(0, count))
                    }
                    line2.append("…")
                    break
                }
            }
        }
        val res = WrappedTwoLines(text, line1.toString(), line2.toString())
        cachedWrappedStreet = res
        return res
    }
}
