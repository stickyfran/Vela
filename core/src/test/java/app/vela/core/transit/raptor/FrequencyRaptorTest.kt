package app.vela.core.transit.raptor

import app.vela.core.model.LatLng
import app.vela.core.model.TransitMode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.ZoneId
import java.time.ZonedDateTime

/** Unit tests for [FrequencyRaptor], [TransitNetwork], and [TransitGeometry] using Davis/Sacramento fixtures. */
class FrequencyRaptorTest {
    private val zone = ZoneId.of("America/Los_Angeles")
    private val origin = LatLng(38.5440, -121.7410)
    private val dest = LatLng(38.5440, -121.7010) // ~3.5 km east

    private fun epochAt(year: Int, month: Int, day: Int, hour: Int, minute: Int): Long =
        ZonedDateTime.of(year, month, day, hour, minute, 0, 0, zone).toEpochSecond()

    private fun stop(id: String, name: String, lat: Double, lng: Double) =
        RaptorStop(id = id, name = name, lat = lat, lng = lng)

    private fun uniformProfiles(headwaySec: Int, speedKmh: Double): Array<BucketProfile?> =
        Array(TimeBucket.COUNT) { BucketProfile(headwaySec, speedKmh) }

    private fun cumDistFor(stops: List<RaptorStop>): IntArray {
        val out = IntArray(stops.size)
        for (i in 1 until stops.size) {
            out[i] = out[i - 1] + TransitGeometry.distMeters(
                stops[i - 1].lat, stops[i - 1].lng, stops[i].lat, stops[i].lng,
            ).toInt()
        }
        return out
    }

    private fun networkOf(stops: List<RaptorStop>, patterns: List<RaptorPattern>) = TransitNetwork(
        packId = "test_davis",
        agency = "Unitrans Test",
        zoneId = zone,
        minLat = 38.50,
        maxLat = 38.62,
        minLng = -121.80,
        maxLng = -121.45,
        stops = stops,
        patterns = patterns,
    )

    @Test
    fun `slicePolyline interpolates exact endpoints and preserves interior vertices`() {
        val poly = listOf(
            LatLng(38.5440, -121.7400),
            LatLng(38.5440, -121.7300),
            LatLng(38.5440, -121.7200),
            LatLng(38.5440, -121.7100),
        )
        val cum = TransitGeometry.polylineCumDistM(poly)
        val sliced = TransitGeometry.slicePolyline(poly, cum[1] * 0.5, cum[2] + (cum[3] - cum[2]) * 0.5)
        assertEquals(4, sliced.size)
        assertEquals(38.5440, sliced.first().lat, 1e-6)
        assertEquals(-121.7350, sliced.first().lng, 1e-5)
        assertEquals(-121.7300, sliced[1].lng, 1e-6)
        assertEquals(-121.7200, sliced[2].lng, 1e-6)
        assertEquals(-121.7150, sliced.last().lng, 1e-5)
    }

    @Test
    fun `direct ride returns walk-ride-walk itinerary with sliced path and intermediates`() {
        val stops = listOf(
            stop("s:1", "West Hub", 38.5440, -121.7395),
            stop("s:2", "Midtown A", 38.5440, -121.7280),
            stop("s:3", "Midtown B", 38.5440, -121.7150),
            stop("s:4", "East Hub", 38.5440, -121.7025),
        )
        val pat = RaptorPattern(
            variantId = "u:101",
            line = "42A",
            headsign = "East Hub",
            mode = TransitMode.BUS,
            colorHex = "#0072BC",
            stopIndices = intArrayOf(0, 1, 2, 3),
            cumDistM = cumDistFor(stops),
            profiles = uniformProfiles(headwaySec = 600, speedKmh = 20.0),
        )
        val net = networkOf(stops, listOf(pat))
        val poly = stops.map { LatLng(it.lat, it.lng) }
        val trips = FrequencyRaptor.plan(
            network = net,
            origin = origin,
            destination = dest,
            timeEpochSec = epochAt(2026, 10, 5, 11, 0),
            polylineProvider = { vid -> if (vid == "u:101") poly else null },
        )
        assertEquals(1, trips.size)
        val t = trips[0]
        assertEquals(listOf(TransitMode.WALK, TransitMode.BUS, TransitMode.WALK), t.steps.map { it.mode })
        assertEquals("10 min", t.frequencyText)
        val ride = t.steps[1]
        assertEquals("42A", ride.line?.name)
        assertEquals(3, ride.numStops)
        assertEquals(listOf("Midtown A", "Midtown B"), ride.intermediateStops.map { it.name })
        assertNotNull(ride.path)
        assertTrue(ride.path!!.size >= 2)
        assertNotNull(ride.boardStop?.timeText)
        assertNotNull(ride.alightStop?.timeText)
        assertEquals("Unitrans Test", t.agency)
    }

    @Test
    fun `one-transfer and two-transfer trips connect via footpath transfers`() {
        val stops = listOf(
            stop("s:0", "Start", 38.5440, -121.7400),
            stop("s:1", "Transfer 1A", 38.5440, -121.7280),
            stop("s:2", "Transfer 1B", 38.5450, -121.7280), // ~111 m north
            stop("s:3", "Transfer 2A", 38.5450, -121.7150),
            stop("s:4", "Transfer 2B", 38.5442, -121.7150), // ~89 m south
            stop("s:5", "Finish", 38.5440, -121.7020),
        )
        val p1 = RaptorPattern(
            "u:1", "L1", "T1", TransitMode.BUS, "#111111", false, "A",
            intArrayOf(0, 1), intArrayOf(0, 1050), uniformProfiles(480, 22.0),
        )
        val p2 = RaptorPattern(
            "u:2", "L2", "T2", TransitMode.BUS, "#222222", false, "A",
            intArrayOf(2, 3), intArrayOf(0, 1130), uniformProfiles(480, 22.0),
        )
        val p3 = RaptorPattern(
            "u:3", "L3", "End", TransitMode.BUS, "#333333", false, "A",
            intArrayOf(4, 5), intArrayOf(0, 1130), uniformProfiles(480, 22.0),
        )
        val net2 = networkOf(stops, listOf(p1, p2, p3))
        val trips2 = FrequencyRaptor.plan(net2, origin, dest, timeEpochSec = epochAt(2026, 10, 5, 11, 0))
        assertEquals(1, trips2.size)
        assertEquals(listOf("L1", "L2", "L3"), trips2[0].lines.map { it.name })

        // Direct 1-transfer version (skipping L2)
        val p1b = RaptorPattern(
            "u:1b", "M1", "T2", TransitMode.BUS, "#444444", false, "A",
            intArrayOf(0, 3), intArrayOf(0, 2200), uniformProfiles(480, 24.0),
        )
        val net1 = networkOf(stops, listOf(p1b, p3))
        val trips1 = FrequencyRaptor.plan(net1, origin, dest, timeEpochSec = epochAt(2026, 10, 5, 11, 0))
        assertEquals(1, trips1.size)
        assertEquals(listOf("M1", "L3"), trips1[0].lines.map { it.name })
    }

    @Test
    fun `routePref switches winner between fewer transfers and less walking`() {
        val stops = listOf(
            stop("s:0", "Near Origin", 38.5440, -121.7405),   // ~44 m from origin
            stop("s:1", "Mid", 38.5440, -121.7200),
            stop("s:2", "Near Dest", 38.5440, -121.7015),     // ~44 m from dest
            stop("s:3", "Far Origin", 38.5440, -121.7485),    // ~650 m west
            stop("s:4", "Far Dest", 38.5440, -121.6935),      // ~650 m east
        )
        // Direct slow bus right beside origin and dest.
        val directSlow = RaptorPattern(
            "u:d", "LOCAL", "Near Dest", TransitMode.BUS, "#0072BC", false, "U",
            intArrayOf(0, 2), intArrayOf(0, 3400), uniformProfiles(600, 14.0),
        )
        // Fast 1-transfer express requiring ~650 m walk at each end.
        val xferA = RaptorPattern(
            "u:x1", "EXP1", "Mid", TransitMode.SUBWAY, "#E53935", false, "U",
            intArrayOf(3, 1), intArrayOf(0, 2500), uniformProfiles(240, 55.0),
        )
        val xferB = RaptorPattern(
            "u:x2", "EXP2", "Far Dest", TransitMode.SUBWAY, "#E53935", false, "U",
            intArrayOf(1, 4), intArrayOf(0, 2300), uniformProfiles(240, 55.0),
        )
        val net = networkOf(stops, listOf(directSlow, xferA, xferB))
        val ts = epochAt(2026, 10, 5, 11, 0)

        val fewerTransfers = FrequencyRaptor.plan(net, origin, dest, timeEpochSec = ts, routePref = 2)
        assertTrue(fewerTransfers.isNotEmpty())
        assertEquals(listOf("LOCAL"), fewerTransfers[0].lines.map { it.name })

        val lessWalk = FrequencyRaptor.plan(net, origin, dest, timeEpochSec = ts, routePref = 3)
        assertTrue(lessWalk.isNotEmpty())
        assertEquals(listOf("LOCAL"), lessWalk[0].lines.map { it.name })

        // With a closer fast subway transfer, balanced mode can surface it while fewer-transfers keeps LOCAL.
        val closeFastA = RaptorPattern(
            "u:c1", "SUB1", "Mid", TransitMode.SUBWAY, "#00897B", false, "U",
            intArrayOf(0, 1), intArrayOf(0, 1800), uniformProfiles(180, 65.0),
        )
        val closeFastB = RaptorPattern(
            "u:c2", "SUB2", "Near Dest", TransitMode.SUBWAY, "#00897B", false, "U",
            intArrayOf(1, 2), intArrayOf(0, 1600), uniformProfiles(180, 65.0),
        )
        val net2 = networkOf(stops, listOf(directSlow, closeFastA, closeFastB))
        val balanced = FrequencyRaptor.plan(net2, origin, dest, timeEpochSec = ts, routePref = 0)
        assertEquals(listOf("SUB1", "SUB2"), balanced[0].lines.map { it.name })
        val directPref = FrequencyRaptor.plan(net2, origin, dest, timeEpochSec = ts, routePref = 2)
        assertEquals(listOf("LOCAL"), directPref[0].lines.map { it.name })
    }

    @Test
    fun `live GPS ETA override lets approaching low-frequency bus beat high-frequency line`() {
        val stops = listOf(
            stop("s:0", "Approach", 38.5440, -121.7460),
            stop("s:1", "Board", 38.5440, -121.7405),
            stop("s:2", "Alight", 38.5440, -121.7015),
        )
        val freqHigh = RaptorPattern(
            "u:10", "FREQ", "Alight", TransitMode.BUS, "#111111", false, "U",
            intArrayOf(0, 1, 2), cumDistFor(stops), uniformProfiles(headwaySec = 600, speedKmh = 20.0), // nominal wait 5 min
        )
        val freqLow = RaptorPattern(
            "u:20", "RARE", "Alight", TransitMode.BUS, "#222222", false, "U",
            intArrayOf(0, 1, 2), cumDistFor(stops), uniformProfiles(headwaySec = 1800, speedKmh = 20.0), // nominal wait 15 min
        )
        val net = networkOf(stops, listOf(freqHigh, freqLow))
        val ts = epochAt(2026, 10, 5, 11, 0)
        val access = net.stopsWithin(origin.lat, origin.lng, 500.0)
        val bucket = TimeBucket.fromEpochSec(ts, zone)

        // Without live GPS, FREQ beats RARE easily.
        val offline = FrequencyRaptor.plan(net, origin, dest, timeEpochSec = ts)
        assertEquals("FREQ", offline[0].lines.first().name)

        // Live RARE bus sits ~250 m before Board stop; arriving right as rider walks up.
        val live = listOf(LiveVehicleSample("bus-9", "RARE", "20", 38.5440, -121.7430, 20f))
        val liveArrivals = net.projectLiveVehicles(live, access, bucket)
        assertTrue(liveArrivals.isNotEmpty())

        val withLive = FrequencyRaptor.plan(net, origin, dest, timeEpochSec = ts, liveArrivals = liveArrivals)
        assertEquals("RARE", withLive[0].lines.first().name)
        assertNotNull(withLive[0].steps[1].boardStop?.scheduledText)
    }

    @Test
    fun `time buckets and empirical segmentDurationSec change travel time`() {
        val stops = listOf(
            stop("s:0", "Board", 38.5440, -121.7405),
            stop("s:1", "Alight", 38.5440, -121.7015),
        )
        val dist = TransitGeometry.distMeters(stops[0].lat, stops[0].lng, stops[1].lat, stops[1].lng).toInt()
        val profiles = Array<BucketProfile?>(TimeBucket.COUNT) { null }
        profiles[TimeBucket.WEEKDAY_AM_PEAK.id] = BucketProfile(headwaySec = 480, speedKmh = 12.0)
        profiles[TimeBucket.WEEKDAY_NIGHT.id] = BucketProfile(headwaySec = 480, speedKmh = 30.0)
        val segOverrides = arrayOfNulls<IntArray>(TimeBucket.COUNT)
        segOverrides[TimeBucket.WEEKDAY_MIDDAY.id] = intArrayOf(180) // empirical 3 min segment

        val pat = RaptorPattern(
            "u:1", "B1", "Alight", TransitMode.BUS, "#0072BC", false, "U",
            intArrayOf(0, 1), intArrayOf(0, dist), profiles, segOverrides,
        )
        val net = networkOf(stops, listOf(pat))

        val peak = FrequencyRaptor.plan(net, origin, dest, timeEpochSec = epochAt(2026, 10, 5, 8, 15))
        val night = FrequencyRaptor.plan(net, origin, dest, timeEpochSec = epochAt(2026, 10, 5, 22, 15))
        val midday = FrequencyRaptor.plan(net, origin, dest, timeEpochSec = epochAt(2026, 10, 5, 12, 0))

        val peakDur = peak[0].arrivalEpochSec!! - peak[0].departureEpochSec!!
        val nightDur = night[0].arrivalEpochSec!! - night[0].departureEpochSec!!
        val middayDur = midday[0].arrivalEpochSec!! - midday[0].departureEpochSec!!
        assertTrue("peak ($peakDur) should be slower than night ($nightDur)", peakDur > nightDur)
        assertTrue("empirical midday ($middayDur) should be faster than night ($nightDur)", middayDur < nightDur)
        assertEquals(180, pat.segmentTimeSec(0, TimeBucket.WEEKDAY_MIDDAY))
    }

    @Test
    fun `arriveBy anchors arrivalEpochSec to requested epoch`() {
        val stops = listOf(
            stop("s:0", "Board", 38.5440, -121.7405),
            stop("s:1", "Alight", 38.5440, -121.7015),
        )
        val pat = RaptorPattern(
            "u:1", "B1", "Alight", TransitMode.BUS, "#0072BC", false, "U",
            intArrayOf(0, 1), cumDistFor(stops), uniformProfiles(600, 20.0),
        )
        val targetArrival = epochAt(2026, 10, 5, 14, 30)
        val trips = FrequencyRaptor.plan(networkOf(stops, listOf(pat)), origin, dest, timeMode = 2, timeEpochSec = targetArrival)
        assertEquals(1, trips.size)
        assertEquals(targetArrival, trips[0].arrivalEpochSec)
        assertTrue(trips[0].departureEpochSec!! < targetArrival)
    }

    @Test
    fun `preferModes filters out disallowed modes`() {
        val stops = listOf(
            stop("s:0", "Board", 38.5440, -121.7405),
            stop("s:1", "Alight", 38.5440, -121.7015),
        )
        val bus = RaptorPattern("u:1", "BUS1", "Alight", TransitMode.BUS, "#0072BC", false, "U", intArrayOf(0, 1), cumDistFor(stops), uniformProfiles(600, 20.0))
        val sub = RaptorPattern("u:2", "SUB1", "Alight", TransitMode.SUBWAY, "#E53935", false, "U", intArrayOf(0, 1), cumDistFor(stops), uniformProfiles(600, 40.0))
        val net = networkOf(stops, listOf(bus, sub))
        val trips = FrequencyRaptor.plan(net, origin, dest, preferModes = setOf(1), timeEpochSec = epochAt(2026, 10, 5, 11, 0))
        assertEquals(listOf("SUB1"), trips.map { it.lines.first().name })
    }

    @Test
    fun `anti-loop prevents reboarding same line and deduplicates multiple variants of same line`() {
        val stops = listOf(
            stop("s:0", "A", 38.5440, -121.7405),
            stop("s:1", "B", 38.5440, -121.7200),
            stop("s:2", "C", 38.5440, -121.7015),
        )
        val v1 = RaptorPattern("u:1", "42", "C", TransitMode.BUS, "#0072BC", false, "U", intArrayOf(0, 1, 2), cumDistFor(stops), uniformProfiles(600, 20.0))
        val v2 = RaptorPattern("u:2", "42", "C via detour", TransitMode.BUS, "#0072BC", false, "U", intArrayOf(0, 1, 2), intArrayOf(0, 2100, 4200), uniformProfiles(720, 18.0))
        val trips = FrequencyRaptor.plan(networkOf(stops, listOf(v1, v2)), origin, dest, timeEpochSec = epochAt(2026, 10, 5, 11, 0))
        assertEquals(1, trips.size)
        assertEquals(listOf("42"), trips[0].lines.map { it.name })
    }
}
