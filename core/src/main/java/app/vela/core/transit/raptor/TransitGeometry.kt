package app.vela.core.transit.raptor

import app.vela.core.model.LatLng
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.sqrt

/**
 * Pure JVM geometry helpers for on-device transit routing, live vehicle snapping,
 * and polyline slicing between boarding and alighting stops.
 */
object TransitGeometry {
    const val METERS_PER_DEG_LAT = 111_320.0

    /** Equirectangular distance in meters (accurate within <0.2% over city distances). */
    fun distMeters(aLat: Double, aLng: Double, bLat: Double, bLng: Double): Double {
        val mPerLng = METERS_PER_DEG_LAT * cos(Math.toRadians((aLat + bLat) * 0.5))
        val dx = (bLng - aLng) * mPerLng
        val dy = (bLat - aLat) * METERS_PER_DEG_LAT
        return sqrt(dx * dx + dy * dy)
    }

    /** Projection result of a point onto a single segment [a -> b]. */
    data class SegmentProjection(
        val t: Double,
        val perpDistM: Double,
        val alongDistM: Double,
    )

    /** Projects point (pLat, pLng) onto segment (aLat, aLng) -> (bLat, bLng). */
    fun projectPointToSegment(
        pLat: Double,
        pLng: Double,
        aLat: Double,
        aLng: Double,
        bLat: Double,
        bLng: Double,
    ): SegmentProjection {
        val mPerLng = METERS_PER_DEG_LAT * cos(Math.toRadians((aLat + bLat) * 0.5))
        val bx = (bLng - aLng) * mPerLng
        val by = (bLat - aLat) * METERS_PER_DEG_LAT
        val px = (pLng - aLng) * mPerLng
        val py = (pLat - aLat) * METERS_PER_DEG_LAT
        val lenSq = bx * bx + by * by
        if (lenSq < 1e-6) {
            return SegmentProjection(0.0, hypot(px, py), 0.0)
        }
        val t = ((px * bx + py * by) / lenSq).coerceIn(0.0, 1.0)
        val cx = t * bx
        val cy = t * by
        val perp = hypot(px - cx, py - cy)
        val along = t * sqrt(lenSq)
        return SegmentProjection(t, perp, along)
    }

    /** Cumulative distance in meters along [poly] starting at 0.0. */
    fun polylineCumDistM(poly: List<LatLng>): DoubleArray {
        val cum = DoubleArray(poly.size)
        for (i in 1 until poly.size) {
            val prev = poly[i - 1]
            val cur = poly[i]
            cum[i] = cum[i - 1] + distMeters(prev.lat, prev.lng, cur.lat, cur.lng)
        }
        return cum
    }

    /**
     * Slices [poly] between [startDistM] and [endDistM] along cumulative distance,
     * interpolating exact endpoints. Returns an empty list if [poly] has fewer than
     * two points or the slice is degenerate.
     */
    fun slicePolyline(poly: List<LatLng>, startDistM: Double, endDistM: Double): List<LatLng> {
        if (poly.size < 2 || endDistM <= startDistM + 1.0) return emptyList()
        val cum = polylineCumDistM(poly)
        val total = cum.last()
        val s = startDistM.coerceIn(0.0, total)
        val e = endDistM.coerceIn(s, total)
        if (e <= s + 1.0) return emptyList()

        val out = ArrayList<LatLng>()
        out.add(interpolateAt(poly, cum, s))
        for (i in 1 until poly.size - 1) {
            val d = cum[i]
            if (d > s + 0.1 && d < e - 0.1) {
                out.add(poly[i])
            }
        }
        out.add(interpolateAt(poly, cum, e))
        return if (out.size >= 2) out else emptyList()
    }

    private fun interpolateAt(poly: List<LatLng>, cum: DoubleArray, distM: Double): LatLng {
        if (distM <= cum[0]) return poly.first()
        val lastIdx = poly.lastIndex
        if (distM >= cum[lastIdx]) return poly.last()
        var lo = 0
        var hi = lastIdx - 1
        while (lo <= hi) {
            val mid = (lo + hi) ushr 1
            if (cum[mid + 1] < distM) {
                lo = mid + 1
            } else if (cum[mid] > distM) {
                hi = mid - 1
            } else {
                lo = mid
                break
            }
        }
        val i = lo.coerceIn(0, lastIdx - 1)
        val segLen = cum[i + 1] - cum[i]
        if (segLen < 1e-6) return poly[i]
        val f = ((distM - cum[i]) / segLen).coerceIn(0.0, 1.0)
        val a = poly[i]
        val b = poly[i + 1]
        return LatLng(
            lat = a.lat + (b.lat - a.lat) * f,
            lng = a.lng + (b.lng - a.lng) * f,
        )
    }
}
