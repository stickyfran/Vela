package app.vela.core.transit.raptor

import app.vela.core.model.LatLng
import app.vela.core.model.TransitMode
import java.time.DayOfWeek
import java.time.Instant
import java.time.ZoneId
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.roundToInt

/**
 * Six weekly/hourly service buckets shared by on-device Frequency-RAPTOR packs
 * and future server-side travel-time aggregation pipelines.
 */
enum class TimeBucket(val id: Int) {
    WEEKDAY_AM_PEAK(0), // Mon-Fri 07:00-09:59
    WEEKDAY_MIDDAY(1),  // Mon-Fri 10:00-15:59
    WEEKDAY_PM_PEAK(2), // Mon-Fri 16:00-19:59
    WEEKDAY_NIGHT(3),   // Mon-Fri 20:00-06:59
    WEEKEND_DAY(4),     // Sat-Sun 07:00-20:59
    WEEKEND_NIGHT(5);   // Sat-Sun 21:00-06:59

    companion object {
        const val COUNT = 6

        fun fromEpochSec(epochSec: Long, zoneId: ZoneId): TimeBucket {
            val zdt = Instant.ofEpochSecond(epochSec).atZone(zoneId)
            val hour = zdt.hour
            val weekend = zdt.dayOfWeek == DayOfWeek.SATURDAY || zdt.dayOfWeek == DayOfWeek.SUNDAY
            return if (weekend) {
                if (hour in 7..20) WEEKEND_DAY else WEEKEND_NIGHT
            } else {
                when (hour) {
                    in 7..9 -> WEEKDAY_AM_PEAK
                    in 10..15 -> WEEKDAY_MIDDAY
                    in 16..19 -> WEEKDAY_PM_PEAK
                    else -> WEEKDAY_NIGHT
                }
            }
        }

        fun fromId(id: Int): TimeBucket? = entries.firstOrNull { it.id == id }
    }
}

data class RaptorStop(
    val id: String,
    val name: String,
    val lat: Double,
    val lng: Double,
    val isSuburban: Boolean = false,
)

data class BucketProfile(
    val headwaySec: Int,
    val speedKmh: Double,
    val sampleCount: Int = 0,
)

data class StopDist(
    val stopIdx: Int,
    val distM: Double,
)

data class FootTransfer(
    val toStopIdx: Int,
    val distM: Double,
    val walkSec: Int,
)

data class LiveVehicleSample(
    val id: String,
    val line: String,
    val variantSuffix: String?,
    val lat: Double,
    val lng: Double,
    val speedKmh: Float = 0f,
)

/**
 * One directed route variant with ordered stops, cumulative distance along the real polyline,
 * per-bucket headway/speed profiles, and optional per-segment empirical travel times.
 */
class RaptorPattern(
    val variantId: String,
    val line: String,
    val headsign: String,
    val mode: TransitMode = TransitMode.BUS,
    val colorHex: String? = null,
    val isSuburban: Boolean = false,
    val agency: String = "",
    val stopIndices: IntArray,
    val cumDistM: IntArray,
    val profiles: Array<BucketProfile?> = arrayOfNulls(TimeBucket.COUNT),
    val segmentDurationSec: Array<IntArray?>? = null,
) {
    val lineUpper: String = line.trim().uppercase(Locale.ROOT)
    val variantSuffix: String = variantId.substringAfter(':', variantId).trim().uppercase(Locale.ROOT)

    fun profileFor(bucket: TimeBucket): BucketProfile {
        profiles.getOrNull(bucket.id)?.let { return it }
        return defaultProfile(bucket, isSuburban)
    }

    /** Duration in seconds from stop [segIdx] to stop [segIdx + 1]. */
    fun segmentTimeSec(segIdx: Int, bucket: TimeBucket): Int {
        val empirical = segmentDurationSec?.getOrNull(bucket.id)?.getOrNull(segIdx)
        if (empirical != null && empirical > 0) return empirical
        val distM = (cumDistM[segIdx + 1] - cumDistM[segIdx]).coerceAtLeast(30)
        val speedMps = profileFor(bucket).speedKmh.coerceIn(6.0, 90.0) / 3.6
        val dwellSec = if (isSuburban) 10.0 else 14.0
        return (distM / speedMps + dwellSec).roundToInt().coerceAtLeast(15)
    }

    /** Summed travel time in seconds from stop sequence [fromSeq] to [toSeq]. */
    fun travelTimeSec(fromSeq: Int, toSeq: Int, bucket: TimeBucket): Int {
        if (toSeq <= fromSeq) return 0
        var total = 0
        for (s in fromSeq until toSeq) {
            total += segmentTimeSec(s, bucket)
        }
        return total
    }

    companion object {
        fun defaultProfile(bucket: TimeBucket, isSuburban: Boolean): BucketProfile = if (isSuburban) {
            when (bucket) {
                TimeBucket.WEEKDAY_AM_PEAK -> BucketProfile(headwaySec = 1200, speedKmh = 28.0)
                TimeBucket.WEEKDAY_MIDDAY -> BucketProfile(headwaySec = 1500, speedKmh = 32.0)
                TimeBucket.WEEKDAY_PM_PEAK -> BucketProfile(headwaySec = 1200, speedKmh = 27.0)
                TimeBucket.WEEKDAY_NIGHT -> BucketProfile(headwaySec = 2400, speedKmh = 36.0)
                TimeBucket.WEEKEND_DAY -> BucketProfile(headwaySec = 1800, speedKmh = 33.0)
                TimeBucket.WEEKEND_NIGHT -> BucketProfile(headwaySec = 2700, speedKmh = 37.0)
            }
        } else {
            when (bucket) {
                TimeBucket.WEEKDAY_AM_PEAK -> BucketProfile(headwaySec = 600, speedKmh = 14.5)
                TimeBucket.WEEKDAY_MIDDAY -> BucketProfile(headwaySec = 780, speedKmh = 18.0)
                TimeBucket.WEEKDAY_PM_PEAK -> BucketProfile(headwaySec = 600, speedKmh = 13.5)
                TimeBucket.WEEKDAY_NIGHT -> BucketProfile(headwaySec = 1500, speedKmh = 22.0)
                TimeBucket.WEEKEND_DAY -> BucketProfile(headwaySec = 900, speedKmh = 19.0)
                TimeBucket.WEEKEND_NIGHT -> BucketProfile(headwaySec = 1800, speedKmh = 22.5)
            }
        }
    }
}

/**
 * In-memory indexed transit graph backing Frequency-RAPTOR and live GPS arrival projection.
 */
class TransitNetwork(
    val packId: String,
    val agency: String,
    val zoneId: ZoneId,
    val minLat: Double,
    val maxLat: Double,
    val minLng: Double,
    val maxLng: Double,
    val stops: List<RaptorStop>,
    val patterns: List<RaptorPattern>,
) {
    private val spatialGrid: HashMap<Long, IntArray>
    val stopPatterns: Array<LongArray>
    private val transferCache = ConcurrentHashMap<Int, List<FootTransfer>>()

    init {
        val gridBuckets = HashMap<Long, MutableList<Int>>()
        for (i in stops.indices) {
            val s = stops[i]
            val key = cellKey(cellOf(s.lat), cellOf(s.lng))
            gridBuckets.getOrPut(key) { ArrayList(4) }.add(i)
        }
        spatialGrid = HashMap(gridBuckets.size * 2)
        for ((k, list) in gridBuckets) {
            spatialGrid[k] = list.toIntArray()
        }

        val reverse = Array(stops.size) { ArrayList<Long>() }
        for (pIdx in patterns.indices) {
            val pat = patterns[pIdx]
            for (seq in pat.stopIndices.indices) {
                val stopIdx = pat.stopIndices[seq]
                if (stopIdx in reverse.indices) {
                    reverse[stopIdx].add(packPatternRef(pIdx, seq))
                }
            }
        }
        stopPatterns = Array(stops.size) { i -> reverse[i].toLongArray() }
    }

    fun covers(origin: LatLng, dest: LatLng): Boolean =
        origin.lat in minLat..maxLat && origin.lng in minLng..maxLng &&
            dest.lat in minLat..maxLat && dest.lng in minLng..maxLng

    fun stopsWithin(lat: Double, lng: Double, radiusM: Double): List<StopDist> {
        if (stops.isEmpty() || radiusM <= 0.0) return emptyList()
        val cosLat = cos(Math.toRadians(lat)).coerceAtLeast(0.1)
        val dLatCells = ceil(radiusM / TransitGeometry.METERS_PER_DEG_LAT / CELL_DEG).toInt() + 1
        val dLngCells = ceil(radiusM / (TransitGeometry.METERS_PER_DEG_LAT * cosLat) / CELL_DEG).toInt() + 1
        val cLat = cellOf(lat)
        val cLng = cellOf(lng)
        val out = ArrayList<StopDist>()
        for (dy in -dLatCells..dLatCells) {
            for (dx in -dLngCells..dLngCells) {
                val ids = spatialGrid[cellKey(cLat + dy, cLng + dx)] ?: continue
                for (stopIdx in ids) {
                    val s = stops[stopIdx]
                    val d = TransitGeometry.distMeters(lat, lng, s.lat, s.lng)
                    if (d <= radiusM) {
                        out.add(StopDist(stopIdx, d))
                    }
                }
            }
        }
        out.sortBy { it.distM }
        return out
    }

    fun transfersFrom(stopIdx: Int, maxWalkM: Double): List<FootTransfer> {
        if (stopIdx !in stops.indices || maxWalkM <= 0.0) return emptyList()
        if (maxWalkM > MAX_PREINDEX_TRANSFER_M) {
            return computeTransfers(stopIdx, maxWalkM)
        }
        val cached = transferCache.getOrPut(stopIdx) {
            computeTransfers(stopIdx, MAX_PREINDEX_TRANSFER_M)
        }
        return if (maxWalkM >= MAX_PREINDEX_TRANSFER_M) cached else cached.filter { it.distM <= maxWalkM }
    }

    private fun computeTransfers(stopIdx: Int, maxWalkM: Double): List<FootTransfer> {
        val origin = stops[stopIdx]
        val nearby = stopsWithin(origin.lat, origin.lng, maxWalkM)
        if (nearby.size <= 1) return emptyList()
        val out = ArrayList<FootTransfer>(nearby.size - 1)
        for (sd in nearby) {
            if (sd.stopIdx == stopIdx) continue
            out.add(FootTransfer(sd.stopIdx, sd.distM, walkSec(sd.distM)))
        }
        return out
    }

    fun liveKey(patternIdx: Int, stopIdx: Int): Long =
        (patternIdx.toLong() shl 32) or (stopIdx.toLong() and 0xFFFFFFFFL)

    /**
     * Projects live GPS vehicles onto candidate patterns serving [accessStops] and computes
     * estimated seconds until arrival at each matching boarding stop.
     */
    fun projectLiveVehicles(
        vehicles: List<LiveVehicleSample>,
        accessStops: List<StopDist>,
        bucket: TimeBucket,
    ): Map<Long, IntArray> {
        if (vehicles.isEmpty() || accessStops.isEmpty()) return emptyMap()
        val accessStopSet = HashSet<Int>(accessStops.size * 2)
        for (sd in accessStops) accessStopSet.add(sd.stopIdx)

        val candidatePatterns = HashSet<Int>()
        for (sd in accessStops) {
            for (ref in stopPatterns[sd.stopIdx]) {
                candidatePatterns.add(unpackPatternIdx(ref))
            }
        }
        if (candidatePatterns.isEmpty()) return emptyMap()

        val lineVariantToPatterns = HashMap<String, MutableList<Int>>()
        val lineToPatterns = HashMap<String, MutableList<Int>>()
        for (pIdx in candidatePatterns) {
            val pat = patterns[pIdx]
            if (pat.stopIndices.size < 2) continue
            lineToPatterns.getOrPut(pat.lineUpper) { ArrayList() }.add(pIdx)
            if (pat.variantSuffix.isNotEmpty()) {
                val key = "${pat.lineUpper}\u0000${pat.variantSuffix}"
                lineVariantToPatterns.getOrPut(key) { ArrayList() }.add(pIdx)
            }
        }

        val arrivals = HashMap<Long, MutableList<Int>>()
        for (v in vehicles) {
            val lineKey = v.line.trim().uppercase(Locale.ROOT)
            if (lineKey.isEmpty()) continue
            val varSuffix = v.variantSuffix?.trim()?.uppercase(Locale.ROOT).orEmpty()
            val exact = if (varSuffix.isNotEmpty()) lineVariantToPatterns["$lineKey\u0000$varSuffix"] else null
            val targetPatterns: List<Int>
            val maxPerpM: Double
            if (!exact.isNullOrEmpty()) {
                targetPatterns = exact
                maxPerpM = LIVE_VARIANT_SNAP_M
            } else {
                targetPatterns = lineToPatterns[lineKey] ?: continue
                maxPerpM = LIVE_LINE_FALLBACK_SNAP_M
            }

            for (pIdx in targetPatterns) {
                val pat = patterns[pIdx]
                var bestSeg = -1
                var bestPerp = maxPerpM
                var bestT = 0.0
                for (s in 0 until pat.stopIndices.size - 1) {
                    val a = stops[pat.stopIndices[s]]
                    val b = stops[pat.stopIndices[s + 1]]
                    val proj = TransitGeometry.projectPointToSegment(v.lat, v.lng, a.lat, a.lng, b.lat, b.lng)
                    if (proj.perpDistM <= bestPerp) {
                        bestPerp = proj.perpDistM
                        bestSeg = s
                        bestT = proj.t
                    }
                }
                if (bestSeg < 0) continue

                val segStartCum = pat.cumDistM[bestSeg].toDouble()
                val segEndCum = pat.cumDistM[bestSeg + 1].toDouble()
                val busCumDistM = segStartCum + bestT * (segEndCum - segStartCum)

                for (b in bestSeg until pat.stopIndices.size) {
                    val stopIdx = pat.stopIndices[b]
                    if (stopIdx !in accessStopSet) continue
                    val deltaM = pat.cumDistM[b] - busCumDistM
                    if (deltaM < -60.0) continue
                    if (deltaM > LIVE_MAX_APPROACH_M) break
                    val etaSec = if (b == bestSeg) {
                        30
                    } else {
                        val remSeg = ((1.0 - bestT) * pat.segmentTimeSec(bestSeg, bucket)).roundToInt()
                        (remSeg + pat.travelTimeSec(bestSeg + 1, b, bucket)).coerceAtLeast(30)
                    }
                    arrivals.getOrPut(liveKey(pIdx, stopIdx)) { ArrayList(4) }.add(etaSec)
                }
            }
        }

        if (arrivals.isEmpty()) return emptyMap()
        val out = HashMap<Long, IntArray>(arrivals.size * 2)
        for ((k, list) in arrivals) {
            list.sort()
            out[k] = list.toIntArray()
        }
        return out
    }

    companion object {
        private const val CELL_DEG = 0.005
        private const val MAX_PREINDEX_TRANSFER_M = 400.0
        private const val LIVE_VARIANT_SNAP_M = 250.0
        private const val LIVE_LINE_FALLBACK_SNAP_M = 120.0
        private const val LIVE_MAX_APPROACH_M = 12_000.0

        /** Street-adjusted walking time at 1.3 m/s with a 1.25x detour factor. */
        fun walkSec(distM: Double): Int =
            ceil(distM * 1.25 / 1.3).toInt().coerceAtLeast(15)

        fun packPatternRef(patternIdx: Int, seq: Int): Long =
            (patternIdx.toLong() shl 32) or (seq.toLong() and 0xFFFFFFFFL)

        fun unpackPatternIdx(ref: Long): Int = (ref ushr 32).toInt()

        fun unpackSeq(ref: Long): Int = (ref and 0xFFFFFFFFL).toInt()

        private fun cellOf(coord: Double): Int = floor(coord / CELL_DEG).toInt()

        private fun cellKey(latCell: Int, lngCell: Int): Long =
            (latCell.toLong() shl 32) or (lngCell.toLong() and 0xFFFFFFFFL)
    }
}
