package com.pulsarnav.app.wifi

import com.pulsarnav.app.data.AppSettings
import com.pulsarnav.app.model.Maneuver
import com.pulsarnav.app.wifi.TftCockpitDisplayController.LiveMapTouchZone
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.roundToLong

class TftNavigationMapEngineTest {

    private fun encodePolyline6(points: List<GeoPoint>): String {
        val sb = StringBuilder()
        var prevLat = 0L
        var prevLng = 0L
        for (pt in points) {
            val lat = (pt.lat * 1e6).roundToLong()
            val lng = (pt.lng * 1e6).roundToLong()
            appendSigned(lat - prevLat, sb)
            appendSigned(lng - prevLng, sb)
            prevLat = lat
            prevLng = lng
        }
        return sb.toString()
    }

    private fun appendSigned(value: Long, sb: StringBuilder) {
        var v = if (value < 0) (value shl 1).inv() else (value shl 1)
        while (v >= 0x20) {
            sb.append(((0x20L or (v and 0x1FL)) + 63L).toInt().toChar())
            v = v shr 5
        }
        sb.append((v + 63L).toInt().toChar())
    }

    @Test
    fun parseSharedMapInput_parsesShortLinksPinsGeoNavAndQueries() {
        val shortLink = TftMapMathAndParser.parseSharedMapInput("Nandi Hills https://maps.app.goo.gl/xyz123abc")
        assertNotNull(shortLink)
        assertEquals("https://maps.app.goo.gl/xyz123abc", shortLink?.urlToResolve)
        assertEquals("Nandi Hills", shortLink?.label)

        val bangUrl = TftMapMathAndParser.parseSharedMapInput(
            "https://www.google.com/maps/place/Cubbon+Park/@12.9710,77.5900,15z/data=!3m1!4b1!4m6!3m5!1s0x0:0x0!8m2!3d12.9763!4d77.5929"
        )
        assertNotNull(bangUrl)
        assertEquals("Cubbon Park", bangUrl?.label)
        assertEquals(12.9763, bangUrl?.lat ?: 0.0, 1e-4)
        assertEquals(77.5929, bangUrl?.lng ?: 0.0, 1e-4)
        assertNull(bangUrl?.urlToResolve)

        val atUrl = TftMapMathAndParser.parseSharedMapInput("https://www.google.com/maps/@12.9716,77.5946,16z")
        assertNotNull(atUrl)
        assertEquals(12.9716, atUrl?.lat ?: 0.0, 1e-4)
        assertEquals(77.5946, atUrl?.lng ?: 0.0, 1e-4)

        val geoUri = TftMapMathAndParser.parseSharedMapInput("geo:13.0827,80.2707?q=Marina+Beach")
        assertNotNull(geoUri)
        assertEquals("Marina Beach", geoUri?.label)
        assertEquals(13.0827, geoUri?.lat ?: 0.0, 1e-4)
        assertEquals(80.2707, geoUri?.lng ?: 0.0, 1e-4)

        val navUri = TftMapMathAndParser.parseSharedMapInput("google.navigation:q=19.0760,72.8777")
        assertNotNull(navUri)
        assertEquals(19.0760, navUri?.lat ?: 0.0, 1e-4)
        assertEquals(72.8777, navUri?.lng ?: 0.0, 1e-4)

        val plainQuery = TftMapMathAndParser.parseSharedMapInput("MG Road Bengaluru")
        assertNotNull(plainQuery)
        assertNull(plainQuery?.lat)
        assertEquals("MG Road Bengaluru", plainQuery?.query)

        val sharedRouteText = TftMapMathAndParser.parseSharedMapInput(
            "Shared route\nFrom Current Location to Ambattur Industrial Estate via NH48.\n\n35 min (24 km)\nhttps://maps.app.goo.gl/xyz123abc"
        )
        assertNotNull(sharedRouteText)
        assertEquals("https://maps.app.goo.gl/xyz123abc", sharedRouteText?.urlToResolve)
        assertEquals("Ambattur Industrial Estate", sharedRouteText?.label)

        val dirPathTarget = TftMapMathAndParser.parseGoogleMapsUrl("https://www.google.com/maps/dir/Current+Location/Ambattur+Estate,+Chennai")
        assertNotNull(dirPathTarget)
        assertEquals("Ambattur Estate, Chennai", dirPathTarget?.query)

        val dirCoordsTarget = TftMapMathAndParser.parseGoogleMapsUrl("https://www.google.com/maps/dir/13.0827,80.2707/13.0900,80.1600")
        assertNotNull(dirCoordsTarget)
        assertEquals(13.0900, dirCoordsTarget?.lat ?: 0.0, 1e-4)
        assertEquals(80.1600, dirCoordsTarget?.lng ?: 0.0, 1e-4)

        val daddrTarget = TftMapMathAndParser.parseGoogleMapsUrl("https://maps.google.com/?daddr=Ambattur+Estate")
        assertNotNull(daddrTarget)
        assertEquals("Ambattur Estate", daddrTarget?.query)

        val destParamTarget = TftMapMathAndParser.parseGoogleMapsUrl("https://www.google.com/maps/dir/?api=1&destination=13.0827,80.2707")
        assertNotNull(destParamTarget)
        assertEquals(13.0827, destParamTarget?.lat ?: 0.0, 1e-4)
        assertEquals(80.2707, destParamTarget?.lng ?: 0.0, 1e-4)
    }

    @Test
    fun decodePolyline6_andLatLngToWorldPixel_roundTripAccurately() {
        val expected = listOf(
            GeoPoint(12.971600, 77.594600),
            GeoPoint(12.976300, 77.594600),
            GeoPoint(12.976300, 77.599200)
        )
        val encoded = encodePolyline6(expected)
        val decoded = TftMapMathAndParser.decodePolyline6(encoded)

        assertEquals(expected.size, decoded.size)
        for (i in expected.indices) {
            assertEquals(expected[i].lat, decoded[i].lat, 1e-5)
            assertEquals(expected[i].lng, decoded[i].lng, 1e-5)
        }

        val (wx0, wy0) = TftMapMathAndParser.latLngToWorldPixel(0.0, 0.0, zoom = 16)
        val expectedCenter = 256.0 * (1 shl 16) / 2.0
        assertEquals(expectedCenter, wx0, 1e-3)
        assertEquals(expectedCenter, wy0, 1e-3)

        val (_, wyNorth) = TftMapMathAndParser.latLngToWorldPixel(12.9716, 77.5946, zoom = 16)
        assertTrue(wyNorth < wy0)
    }

    @Test
    fun mapOsrmManeuver_coversCommonTurnForkRampRoundaboutAndArrive() {
        assertEquals(Maneuver.DESTINATION_REACHED, TftMapMathAndParser.mapOsrmManeuver("arrive", ""))
        assertEquals(Maneuver.TURN_LEFT, TftMapMathAndParser.mapOsrmManeuver("turn", "left"))
        assertEquals(Maneuver.TURN_SLIGHT_RIGHT, TftMapMathAndParser.mapOsrmManeuver("turn", "slight right"))
        assertEquals(Maneuver.U_TURN_RIGHT, TftMapMathAndParser.mapOsrmManeuver("turn", "uturn"))
        assertEquals(Maneuver.FORK_LEFT, TftMapMathAndParser.mapOsrmManeuver("fork", "slight left"))
        assertEquals(Maneuver.RAMP_RIGHT, TftMapMathAndParser.mapOsrmManeuver("off ramp", "right"))
        assertEquals(Maneuver.ROUNDABOUT_RIGHT, TftMapMathAndParser.mapOsrmManeuver("roundabout", "right"))
        assertEquals(Maneuver.MERGE, TftMapMathAndParser.mapOsrmManeuver("merge", "slight left"))
    }

    @Test
    fun parseOsrmRouteResponse_andComputeRouteProgress_tracksStepsArrivalAndOffRoute() {
        val origin = GeoPoint(12.9716, 77.5946)
        val midTurn = GeoPoint(12.9761, 77.5946) // ~500m north
        val dest = GeoPoint(12.9761, 77.5900)    // ~500m west
        val encoded = encodePolyline6(listOf(origin, midTurn, dest))

        val leg1Dist = TftMapMathAndParser.haversineMeters(origin.lat, origin.lng, midTurn.lat, midTurn.lng)
        val leg2Dist = TftMapMathAndParser.haversineMeters(midTurn.lat, midTurn.lng, dest.lat, dest.lng)
        val totalDist = leg1Dist + leg2Dist

        val osrmJson = """
            {
              "code": "Ok",
              "routes": [{
                "geometry": "$encoded",
                "distance": $totalDist,
                "duration": 120.0,
                "legs": [{
                  "steps": [
                    {
                      "distance": $leg1Dist,
                      "duration": 60.0,
                      "name": "Kasturba Road",
                      "maneuver": { "type": "depart", "modifier": "straight", "location": [${origin.lng}, ${origin.lat}] }
                    },
                    {
                      "distance": $leg2Dist,
                      "duration": 60.0,
                      "name": "Queens Road",
                      "maneuver": { "type": "turn", "modifier": "left", "location": [${midTurn.lng}, ${midTurn.lat}] }
                    },
                    {
                      "distance": 0.0,
                      "duration": 0.0,
                      "name": "",
                      "maneuver": { "type": "arrive", "location": [${dest.lng}, ${dest.lat}] }
                    }
                  ]
                }]
              }]
            }
        """.trimIndent()

        val route = TftMapMathAndParser.parseOsrmRouteResponse(osrmJson, "Cubbon Park", origin, dest)
        assertNotNull(route)
        route!!
        assertEquals(3, route.steps.size)
        assertEquals(3, route.polyline.size)

        // Rider halfway along leg 1 should see upcoming TURN_LEFT onto Queens Road
        val snapMidLeg1 = TftMapMathAndParser.computeRouteProgress(
            route = route,
            lat = 12.97385,
            lng = 77.5946,
            speedMps = 10f,
            nowMs = 1_700_000_000_000L
        )
        assertFalse(snapMidLeg1.arrived)
        assertEquals(Maneuver.TURN_LEFT, snapMidLeg1.nextStep.maneuver)
        assertEquals("Queens Road", snapMidLeg1.nextStep.streetName)
        assertTrue(snapMidLeg1.distanceToNextTurnMeters in 180..320)
        assertTrue(snapMidLeg1.offRouteMeters < 10.0)

        // Rider near destination should trigger arrival
        val snapArrived = TftMapMathAndParser.computeRouteProgress(
            route = route,
            lat = 12.9761,
            lng = 77.5901,
            speedMps = 2f
        )
        assertTrue(snapArrived.arrived)
        assertEquals(Maneuver.DESTINATION_REACHED, snapArrived.nextStep.maneuver)
        assertEquals(0, snapArrived.distanceToNextTurnMeters)

        // Rider shifted 250m east should exceed off-route threshold
        val snapOffRoute = TftMapMathAndParser.computeRouteProgress(
            route = route,
            lat = 12.97385,
            lng = 77.5975,
            speedMps = 8f
        )
        assertTrue(snapOffRoute.offRouteMeters > TftMapMathAndParser.OFF_ROUTE_REROUTE_THRESHOLD_M)
    }

    @Test
    fun screenCastTransform_normalizesCaptureSizeAspectCropsAndFitRect() {
        val portraitSize = TftScreenCastTransform.computeCaptureDimensions(1080, 2400, maxEdge = 960)
        assertEquals(432, portraitSize.width)
        assertEquals(960, portraitSize.height)

        val tallLandscapeSize = TftScreenCastTransform.computeCaptureDimensions(2400, 1080, maxEdge = 960)
        assertEquals(960, tallLandscapeSize.width)
        assertEquals(432, tallLandscapeSize.height)

        val portraitCrop = TftScreenCastTransform.computeSourceCropRect(
            contentRect = IntRect(0, 0, 432, 960),
            targetW = 800,
            targetH = 480,
            layoutMode = AppSettings.CAST_LAYOUT_FILL
        )
        assertEquals(432, portraitCrop.width)
        // 432 / (800/480) = 259.2 -> 259; top-biased 0.15 keeps top turn banner in view (~105px)
        assertEquals(259, portraitCrop.height)
        assertTrue(portraitCrop.top in 80..130)

        val ultraWideCrop = TftScreenCastTransform.computeSourceCropRect(
            contentRect = IntRect(0, 0, 960, 432),
            targetW = 800,
            targetH = 480,
            layoutMode = AppSettings.CAST_LAYOUT_FILL
        )
        assertEquals(432, ultraWideCrop.height)
        // 432 * (800/480) = 720
        assertEquals(720, ultraWideCrop.width)
        assertEquals(120, ultraWideCrop.left)

        val fitCrop = TftScreenCastTransform.computeSourceCropRect(
            contentRect = IntRect(0, 0, 432, 960),
            layoutMode = AppSettings.CAST_LAYOUT_FIT
        )
        assertEquals(IntRect(0, 0, 432, 960), fitCrop)

        val fitDst = TftScreenCastTransform.computeFitDestinationRect(srcW = 432, srcH = 960, targetW = 800, targetH = 480)
        assertEquals(480, fitDst.height)
        assertEquals(216, fitDst.width)
        assertEquals((800 - 216) / 2, fitDst.left)
    }

    @Test
    fun resolveLiveMapTouchZone_mapsRightRailAndDaylightStrip() {
        assertEquals(LiveMapTouchZone.NONE, TftCockpitDisplayController.resolveLiveMapTouchZone(0, 760, 144))
        assertEquals(LiveMapTouchZone.ZOOM_IN, TftCockpitDisplayController.resolveLiveMapTouchZone(9, 760, 144))
        assertEquals(LiveMapTouchZone.ZOOM_OUT, TftCockpitDisplayController.resolveLiveMapTouchZone(5, 760, 198))
        assertEquals(LiveMapTouchZone.TOGGLE_HEADING, TftCockpitDisplayController.resolveLiveMapTouchZone(9, 760, 252))
        assertEquals(LiveMapTouchZone.TOGGLE_DAYLIGHT, TftCockpitDisplayController.resolveLiveMapTouchZone(9, 120, 350))
        assertEquals(LiveMapTouchZone.NONE, TftCockpitDisplayController.resolveLiveMapTouchZone(9, 300, 200))
    }

    @Test
    fun cellularNetworkHttp_resolvesGeoAndIntentRedirectsWithoutThrowing() {
        val (geoTarget, continueGeo) = CellularNetworkHttp.resolveRedirectTarget(
            "https://maps.app.goo.gl/abc",
            "geo:12.9716,77.5946?q=Cubbon+Park"
        )
        assertEquals("geo:12.9716,77.5946?q=Cubbon+Park", geoTarget)
        assertFalse(continueGeo)

        val (fallbackUrl, continueFallback) = CellularNetworkHttp.resolveRedirectTarget(
            "https://maps.app.goo.gl/abc",
            "intent://maps.google.com/maps?q=12.9716,77.5946#Intent;scheme=https;package=com.google.android.apps.maps;S.browser_fallback_url=https%3A%2F%2Fwww.google.com%2Fmaps%3Fq%3D12.9716%2C77.5946;end"
        )
        assertEquals("https://www.google.com/maps?q=12.9716,77.5946", fallbackUrl)
        assertTrue(continueFallback)

        val (schemeRebuilt, continueScheme) = CellularNetworkHttp.resolveRedirectTarget(
            "https://maps.app.goo.gl/abc",
            "intent://www.google.com/maps/@12.9716,77.5946,16z#Intent;scheme=https;end"
        )
        assertEquals("https://www.google.com/maps/@12.9716,77.5946,16z", schemeRebuilt)
        assertTrue(continueScheme)
    }

    @Test
    fun activeRoutePlan_precomputedMercatorCoordsMatchLatLngToWorldPixel() {
        val pts = listOf(GeoPoint(12.9716, 77.5946), GeoPoint(12.9760, 77.5900))
        val plan = ActiveRoutePlan(
            destinationLabel = "Cubbon",
            destination = pts.last(),
            origin = pts.first(),
            polyline = pts,
            cumulativeMeters = doubleArrayOf(0.0, 700.0),
            steps = emptyList(),
            totalDistanceMeters = 700.0,
            totalDurationSeconds = 90.0
        )
        val zoom = 16
        val worldScale = 256.0 * (1 shl zoom)
        for (i in pts.indices) {
            val (expectedX, expectedY) = TftMapMathAndParser.latLngToWorldPixel(pts[i].lat, pts[i].lng, zoom)
            assertEquals(expectedX, plan.normMercatorX[i] * worldScale, 1e-6)
            assertEquals(expectedY, plan.normMercatorY[i] * worldScale, 1e-6)
        }
        val (destX, destY) = TftMapMathAndParser.latLngToWorldPixel(pts.last().lat, pts.last().lng, zoom)
        assertEquals(destX, plan.destNormX * worldScale, 1e-6)
        assertEquals(destY, plan.destNormY * worldScale, 1e-6)
    }

    @Test
    fun recentDestinations_parsesAppendsDeduplicatesAndCaps() {
        val json0 = "[]"
        val d1 = RecentDestination("Ambattur Estate Rd", 13.0827, 80.2707)
        val d2 = RecentDestination("Marina Beach", 13.0499, 80.2824)
        val json1 = TftMapMathAndParser.appendRecentDest(json0, d1, maxCount = 3)
        val parsed1 = TftMapMathAndParser.parseRecentDests(json1)
        assertEquals(1, parsed1.size)
        assertEquals("Ambattur Estate Rd", parsed1[0].name)

        val json2 = TftMapMathAndParser.appendRecentDest(json1, d2, maxCount = 3)
        val parsed2 = TftMapMathAndParser.parseRecentDests(json2)
        assertEquals(2, parsed2.size)
        assertEquals("Marina Beach", parsed2[0].name)
        assertEquals("Ambattur Estate Rd", parsed2[1].name)

        // Adding d1 again should bring it to the front without duplicates
        val json3 = TftMapMathAndParser.appendRecentDest(json2, d1, maxCount = 3)
        val parsed3 = TftMapMathAndParser.parseRecentDests(json3)
        assertEquals(2, parsed3.size)
        assertEquals("Ambattur Estate Rd", parsed3[0].name)
        assertEquals("Marina Beach", parsed3[1].name)
    }

    @Test
    fun computeRouteProgress_flagsRerouteNeededOnMissedTurnOrOffRoute() {
        val origin = GeoPoint(12.9716, 77.5946)
        val midTurn = GeoPoint(12.9761, 77.5946)
        val dest = GeoPoint(12.9761, 77.5900)
        val encoded = encodePolyline6(listOf(origin, midTurn, dest))

        val leg1Dist = TftMapMathAndParser.haversineMeters(origin.lat, origin.lng, midTurn.lat, midTurn.lng)
        val leg2Dist = TftMapMathAndParser.haversineMeters(midTurn.lat, midTurn.lng, dest.lat, dest.lng)
        val totalDist = leg1Dist + leg2Dist

        val osrmJson = """
            {
              "code": "Ok",
              "routes": [{
                "geometry": "$encoded",
                "distance": $totalDist,
                "duration": 120.0,
                "legs": [{
                  "steps": [
                    {
                      "distance": $leg1Dist,
                      "duration": 60.0,
                      "name": "Kasturba Road",
                      "maneuver": { "type": "depart", "modifier": "straight", "location": [${origin.lng}, ${origin.lat}] }
                    },
                    {
                      "distance": $leg2Dist,
                      "duration": 60.0,
                      "name": "Queens Road",
                      "maneuver": { "type": "turn", "modifier": "left", "location": [${midTurn.lng}, ${midTurn.lat}] }
                    },
                    {
                      "distance": 0.0,
                      "duration": 0.0,
                      "name": "",
                      "maneuver": { "type": "arrive", "location": [${dest.lng}, ${dest.lat}] }
                    }
                  ]
                }]
              }]
            }
        """.trimIndent()

        val route = TftMapMathAndParser.parseOsrmRouteResponse(osrmJson, "Cubbon Park", origin, dest)!!

        // On route normal progress: isRerouteNeeded should be false
        val snapNormal = TftMapMathAndParser.computeRouteProgress(
            route = route,
            lat = 12.97385,
            lng = 77.5946,
            speedMps = 8f
        )
        assertFalse(snapNormal.isRerouteNeeded)

        // Off route by 40 meters: isRerouteNeeded should be true
        val snapOffRoute = TftMapMathAndParser.computeRouteProgress(
            route = route,
            lat = 12.97385,
            lng = 77.5950,
            speedMps = 8f
        )
        assertTrue(snapOffRoute.isRerouteNeeded)
    }

    @Test
    fun resolveHeadingUpdate_pointsSouthEvenWithoutReportedSpeedOrBearing() {
        // Fix 0 at start
        val startLat = 13.08270
        val startLng = 80.27070
        val f0 = TftMapMathAndParser.resolveHeadingUpdate(
            lat = startLat,
            lng = startLng,
            timestampMs = 1000L,
            hasPrevFix = false,
            prevLat = 0.0,
            prevLng = 0.0,
            prevTimestampMs = 0L,
            prevBearingDeg = 0f,
            prevHasHeadingLock = false,
            hasReportedSpeed = false,
            reportedSpeedMps = 0f,
            hasReportedBearing = false,
            reportedBearingDeg = 0f,
            anchorLat = 0.0,
            anchorLng = 0.0,
            anchorTimestampMs = 0L
        )
        assertEquals(0f, f0.bearingDeg, 0.1f)
        assertFalse(f0.hasHeadingLock)

        // Small 2.5m south steps without speed/bearing accumulate against anchor until >= 6m
        val step1Lat = startLat - 0.0000225 // ~2.5m south
        val f1 = TftMapMathAndParser.resolveHeadingUpdate(
            lat = step1Lat,
            lng = startLng,
            timestampMs = 2000L,
            hasPrevFix = true,
            prevLat = startLat,
            prevLng = startLng,
            prevTimestampMs = 1000L,
            prevBearingDeg = f0.bearingDeg,
            prevHasHeadingLock = f0.hasHeadingLock,
            hasReportedSpeed = false,
            reportedSpeedMps = 0f,
            hasReportedBearing = true,
            reportedBearingDeg = 0f,
            anchorLat = f0.anchorLat,
            anchorLng = f0.anchorLng,
            anchorTimestampMs = f0.anchorTimestampMs
        )
        assertEquals(startLat, f1.anchorLat, 1e-7)

        // Move to ~7.5m south with bogus reportedBearingDeg = 0f and hasReportedSpeed = false -> must snap to ~180 deg South
        val step2Lat = startLat - 0.0000675
        val f2 = TftMapMathAndParser.resolveHeadingUpdate(
            lat = step2Lat,
            lng = startLng,
            timestampMs = 3000L,
            hasPrevFix = true,
            prevLat = step1Lat,
            prevLng = startLng,
            prevTimestampMs = 2000L,
            prevBearingDeg = f1.bearingDeg,
            prevHasHeadingLock = f1.hasHeadingLock,
            hasReportedSpeed = false,
            reportedSpeedMps = 0f,
            hasReportedBearing = true,
            reportedBearingDeg = 0f,
            anchorLat = f1.anchorLat,
            anchorLng = f1.anchorLng,
            anchorTimestampMs = f1.anchorTimestampMs
        )
        assertTrue(f2.hasHeadingLock)
        assertEquals(180f, f2.bearingDeg, 2.0f)
        assertTrue(f2.speedKmh > 10f)

        // When riding East (~90 deg) with valid GPS bearing, must track East immediately and ignore 1m stationary jitter
        val f3 = TftMapMathAndParser.resolveHeadingUpdate(
            lat = step2Lat,
            lng = startLng + 0.00010,
            timestampMs = 4000L,
            hasPrevFix = true,
            prevLat = step2Lat,
            prevLng = startLng,
            prevTimestampMs = 3000L,
            prevBearingDeg = f2.bearingDeg,
            prevHasHeadingLock = f2.hasHeadingLock,
            hasReportedSpeed = true,
            reportedSpeedMps = 12f,
            hasReportedBearing = true,
            reportedBearingDeg = 90f,
            anchorLat = f2.anchorLat,
            anchorLng = f2.anchorLng,
            anchorTimestampMs = f2.anchorTimestampMs
        )
        assertTrue(f3.bearingDeg in 85f..120f)
    }

    @Test
    fun parseSharedMapInput_preservesTrailingParenLabelOnCoords() {
        val parsed = TftMapMathAndParser.parseSharedMapInput("12.971600,77.594600 (Home)")
        assertNotNull(parsed)
        assertEquals("Home", parsed?.label)
        assertEquals(12.9716, parsed?.lat ?: 0.0, 1e-4)
        assertEquals(77.5946, parsed?.lng ?: 0.0, 1e-4)
    }

    @Test
    fun parsePhotonAndNominatimSearchResults_ranksComputesDistanceAndDeduplicates() {
        val photonJson = """
            {
              "features": [
                {
                  "geometry": { "coordinates": [77.6408, 12.9784] },
                  "properties": { "name": "Indiranagar", "street": "100 Feet Road", "city": "Bengaluru", "state": "Karnataka" }
                },
                {
                  "geometry": { "coordinates": [77.6409, 12.97845] },
                  "properties": { "name": "Indiranagar", "street": "100 Feet Road", "city": "Bengaluru" }
                },
                {
                  "geometry": { "coordinates": [0.0, 0.0] },
                  "properties": { "name": "Null Island" }
                },
                {
                  "geometry": { "coordinates": [77.5946, 12.9716] },
                  "properties": { "street": "MG Road", "city": "Bengaluru" }
                }
              ]
            }
        """.trimIndent()

        val photon = TftMapMathAndParser.parsePhotonSearchResults(photonJson, originLat = 12.9716, originLng = 77.5946)
        assertEquals(2, photon.size)
        assertEquals("Indiranagar", photon[0].title)
        assertTrue(photon[0].subtitle.contains("100 Feet Road"))
        assertTrue((photon[0].distanceMeters ?: 0.0) > 4000.0)
        assertEquals("MG Road", photon[1].title)
        assertTrue((photon[1].distanceMeters ?: 999.0) < 50.0)

        val nominatimJson = """
            [
              {
                "lat": "12.9352",
                "lon": "77.6245",
                "name": "Koramangala",
                "display_name": "Koramangala, Bengaluru, Karnataka, India"
              },
              {
                "lat": "12.9352",
                "lon": "77.6245",
                "name": "Koramangala",
                "display_name": "Koramangala, Bengaluru, India"
              }
            ]
        """.trimIndent()

        val nominatim = TftMapMathAndParser.parseNominatimSearchResults(nominatimJson, originLat = 12.9716, originLng = 77.5946)
        assertEquals(1, nominatim.size)
        assertEquals("Koramangala", nominatim[0].title)
        assertEquals("Bengaluru, Karnataka, India", nominatim[0].subtitle)
        assertTrue((nominatim[0].distanceMeters ?: 0.0) > 4000.0)
    }
}
