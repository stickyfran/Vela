package app.vela.core.data.transit

import app.vela.core.model.TransitItinerary
import app.vela.core.model.TransitLine
import app.vela.core.model.TransitMode
import app.vela.core.model.TransitStep
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** Unit tests for [TransitRanker] generalized-cost scoring, deduplication, and Pareto diversity. */
class TransitRankerTest {
    private fun walk(min: Int) = TransitStep(mode = TransitMode.WALK, durationText = "$min min")
    private fun ride(name: String, min: Int, mode: TransitMode = TransitMode.BUS) =
        TransitStep(mode = mode, durationText = "$min min", line = TransitLine(name = name, mode = mode))

    private fun itinerary(
        label: String,
        depSec: Long,
        totalMin: Int,
        vararg steps: TransitStep,
    ) = TransitItinerary(
        departureEpochSec = depSec,
        arrivalEpochSec = depSec + totalMin * 60L,
        durationText = label,
        lines = steps.mapNotNull { it.line },
        steps = steps.toList(),
    )

    @Test
    fun `generalized cost adapts winner across balanced, fewer transfers, and less walking`() {
        val base = 1_791_275_400L
        // Fast 2-ride option with moderate walk.
        val fastTransfer = itinerary("fast_xfer", base, 24, walk(4), ride("A", 8), ride("B", 8), walk(4))
        // Direct bus with short walk, slightly slower.
        val directShortWalk = itinerary("direct_short", base, 30, walk(2), ride("C", 24), walk(2))
        // Direct express requiring long walk at both ends.
        val directLongWalk = itinerary("direct_long_walk", base, 26, walk(10), ride("D", 10), walk(6))

        val list = listOf(directLongWalk, fastTransfer, directShortWalk)
        val fewerTransfers = TransitRanker.rank(list, routePref = 2)
        assertEquals("direct_short", fewerTransfers.first().durationText)

        val lessWalk = TransitRanker.rank(list, routePref = 3)
        assertEquals("direct_short", lessWalk.first().durationText)

        val balanced = TransitRanker.rank(list, routePref = 0)
        // Balanced keeps direct_short (low walk, 0 transfers) and fast_xfer (fastest) in the set.
        assertTrue(balanced.map { it.durationText }.containsAll(listOf("direct_short", "fast_xfer")))
    }

    @Test
    fun `near-duplicate line sequences within 3 minutes collapse to lower-cost option`() {
        val base = 1_791_275_400L
        val slower = itinerary("slow_42", base, 32, walk(4), ride("42", 24), walk(4))
        val faster = itinerary("fast_42", base + 120, 26, walk(2), ride("42", 22), walk(2))
        val distinctLater = itinerary("later_42", base + 600, 27, walk(2), ride("42", 23), walk(2))

        val ranked = TransitRanker.rank(listOf(slower, faster, distinctLater), routePref = 0)
        assertEquals(listOf("fast_42", "later_42"), ranked.map { it.durationText })
    }

    @Test
    fun `balanced mode surfaces fastest, direct, and least-walk trade-offs`() {
        val base = 1_791_275_400L
        val bestBalanced = itinerary("bal", base, 28, walk(3), ride("S1", 22, TransitMode.SUBWAY), walk(3))
        val fastest = itinerary("fast", base, 24, walk(4), ride("X1", 8), ride("X2", 8), walk(4))
        val leastWalk = itinerary("nowalk", base, 34, walk(1), ride("L1", 31), walk(1))
        val noisyMid = itinerary("mid1", base, 31, walk(5), ride("M1", 21), walk(5))
        val noisyMid2 = itinerary("mid2", base, 32, walk(5), ride("M2", 22), walk(5))

        val out = TransitRanker.rank(listOf(noisyMid, noisyMid2, fastest, leastWalk, bestBalanced), routePref = 0, maxResults = 3)
        assertEquals(3, out.size)
        assertEquals("bal", out[0].durationText)
        assertTrue("expected fastest in top 3: ${out.map { it.durationText }}", out.any { it.durationText == "fast" })
        assertTrue("expected least walk in top 3: ${out.map { it.durationText }}", out.any { it.durationText == "nowalk" })
    }

    @Test
    fun `ridesBeforeWalk ranks rides ahead of Google walk-only reply and preserves empty cases`() {
        val base = 1_791_275_400L
        val googleWalk = itinerary("g_walk", base, 50, walk(50))
        val busRide = itinerary("bus", base, 25, walk(3), ride("10", 19), walk(3))

        assertEquals(emptyList<TransitItinerary>(), TransitRanker.rank(emptyList()))
        assertEquals(listOf("g_walk"), TransitRanker.rank(listOf(googleWalk)).map { it.durationText })
        assertEquals(listOf("bus", "g_walk"), TransitRanker.ridesBeforeWalk(listOf(googleWalk), listOf(googleWalk, busRide)).map { it.durationText })
        assertEquals(listOf("g_walk"), TransitRanker.ridesBeforeWalk(listOf(googleWalk), listOf(googleWalk)).map { it.durationText })
    }
}
