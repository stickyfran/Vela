package app.vela.core.util

import app.vela.core.model.LatLng
import app.vela.core.model.LatLngBounds
import app.vela.core.model.distanceTo
import app.vela.core.search.OpenFarName
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.ln
import kotlin.math.log2
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.tan

/**
 * Pure camera transition and framing policy matching Google Maps' feel:
 *
 * - Short/medium moves and zoom-only changes use direct easing ([Plan.fly] = false), avoiding
 *   MapLibre's parabolic `animateCamera` zoom-out arc on local hops.
 * - Long-distance jumps well beyond the current viewport use a smooth fly-to arc ([Plan.fly] = true)
 *   so the user keeps geographic context.
 * - Search cluster fits are capped at [MAX_SEARCH_FIT_ZOOM], and focusing a place with a sheet
 *   open never zooms out unless flying to a far destination or honoring an explicit zoom.
 */
object CameraMotion {
    data class Plan(val fly: Boolean, val durationMs: Int)

    const val FLY_VIEWPORT_MULT = 3.5
    const val MIN_FLY_DISTANCE_M = 2_500.0
    const val EASE_MIN_MS = 300
    const val EASE_MAX_MS = 750
    const val FLY_MIN_MS = 800
    const val FLY_MAX_MS = 1_400
    const val MAX_SEARCH_FIT_ZOOM = 17.0
    const val DEFAULT_SCREEN_DP = 360.0
    private const val METERS_PER_DP_Z0 = 78_271.517
    private const val WORLD_DP = 512.0

    private fun mercY(lat: Double): Double = ln(tan(PI / 4 + Math.toRadians(lat.coerceIn(-85.0, 85.0)) / 2))

    fun viewportSpanM(lat: Double, zoom: Double, screenMinDp: Double = DEFAULT_SCREEN_DP): Double {
        val cosLat = cos(Math.toRadians(lat.coerceIn(-85.0, 85.0))).coerceAtLeast(0.05)
        val mpd = METERS_PER_DP_Z0 * cosLat / 2.0.pow(zoom.coerceIn(0.0, 22.0))
        return mpd * screenMinDp.coerceAtLeast(100.0)
    }

    fun plan(
        from: LatLng,
        fromZoom: Double,
        to: LatLng,
        toZoom: Double,
        screenMinDp: Double = DEFAULT_SCREEN_DP,
    ): Plan {
        val distM = from.distanceTo(to)
        val refSpanM = maxOf(viewportSpanM(from.lat, fromZoom, screenMinDp), viewportSpanM(to.lat, toZoom, screenMinDp))
        val fly = distM > MIN_FLY_DISTANCE_M && distM > refSpanM * FLY_VIEWPORT_MULT
        return if (fly) {
            val ratio = (distM / refSpanM).coerceAtLeast(1.0)
            val ms = (850.0 + ln(ratio) * 140.0).roundToInt().coerceIn(FLY_MIN_MS, FLY_MAX_MS)
            Plan(true, ms)
        } else {
            val zoomDelta = abs(toZoom - fromZoom)
            val panRatio = (distM / refSpanM).coerceAtMost(FLY_VIEWPORT_MULT)
            val ms = (320.0 + zoomDelta * 55.0 + panRatio * 90.0).roundToInt().coerceIn(EASE_MIN_MS, EASE_MAX_MS)
            Plan(false, ms)
        }
    }

    fun clusterExtentZoom(pts: List<LatLng>, visWdp: Double, visHdp: Double): Double? {
        if (pts.size < 2 || visWdp <= 0.0 || visHdp <= 0.0) return null
        val minLat = pts.minOf { it.lat }
        val maxLat = pts.maxOf { it.lat }
        val minLng = pts.minOf { it.lng }
        val maxLng = pts.maxOf { it.lng }
        val latSpan = maxLat - minLat
        val lngSpan = maxLng - minLng
        if (latSpan <= 0.0 && lngSpan <= 0.0) return null
        OpenFarName.extentZoom(LatLngBounds(minLat, minLng, maxLat, maxLng), visWdp, visHdp)?.let { return it }
        // Collinear points (same latitude or longitude) have zero span on one axis; fall back to
        // the non-zero axis so a north-south or east-west pair is still framed accurately.
        val yZoom = if (latSpan > 0.0) {
            val ySpan = mercY(maxLat) - mercY(minLat)
            if (ySpan > 0.0) log2(visHdp * 2 * PI / (WORLD_DP * ySpan)) else Double.POSITIVE_INFINITY
        } else Double.POSITIVE_INFINITY
        val xZoom = if (lngSpan > 0.0) {
            log2(visWdp * 360.0 / (WORLD_DP * lngSpan))
        } else Double.POSITIVE_INFINITY
        return minOf(xZoom, yZoom).takeIf { it.isFinite() }
    }

    fun clusterCenter(pts: List<LatLng>): LatLng {
        val minLat = pts.minOf { it.lat }
        val maxLat = pts.maxOf { it.lat }
        val minLng = pts.minOf { it.lng }
        val maxLng = pts.maxOf { it.lng }
        return LatLng((minLat + maxLat) / 2.0, (minLng + maxLng) / 2.0)
    }

    fun focusZoom(
        currentZoom: Double,
        baseZoom: Double,
        explicitZoom: Double?,
        sheetVisible: Boolean,
        fly: Boolean,
    ): Double {
        if (explicitZoom != null) return explicitZoom
        return if (sheetVisible && !fly) maxOf(baseZoom, currentZoom.coerceAtMost(19.0)) else baseZoom
    }
}
