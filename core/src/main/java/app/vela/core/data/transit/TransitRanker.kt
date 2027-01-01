package app.vela.core.data.transit

import app.vela.core.model.TransitItinerary
import app.vela.core.model.TransitMode
import kotlin.math.abs

/**
 * Moovit-style generalized-cost scorer, near-duplicate collapser, and Pareto diversity selector
 * for transit planner itineraries (keeps [TransitOrder] intact for exact-contract callers).
 */
object TransitRanker {
    private const val DUP_DEPART_WINDOW_SEC = 180L
    private const val MAX_DIVERSITY_COST_RATIO = 1.55
    private const val MAX_DIVERSITY_EXTRA_SEC = 1500

    private data class Scored(
        val trip: TransitItinerary,
        val cost: Double,
        val totalSec: Int,
        val walkSec: Int,
        val transfers: Int,
        val lineSig: String,
    )

    fun rank(
        trips: List<TransitItinerary>,
        routePref: Int = 0,
        maxResults: Int = 6,
    ): List<TransitItinerary> {
        if (trips.isEmpty() || maxResults <= 0) return emptyList()
        if (trips.size == 1) return trips

        val scored = trips.map { score(it, routePref) }
            .sortedWith(compareBy<Scored>({ it.cost }, { it.totalSec }, { it.transfers }))

        // Collapse near-duplicate line sequences departing within 3 minutes of each other.
        val deduped = ArrayList<Scored>(scored.size)
        for (cand in scored) {
            val isDup = cand.lineSig.isNotEmpty() && deduped.any { kept ->
                kept.lineSig == cand.lineSig && closeDeparture(kept.trip, cand.trip)
            }
            if (!isDup) deduped.add(cand)
        }
        if (deduped.size <= 1 || routePref == 2 || routePref == 3) {
            return deduped.take(maxResults).map { it.trip }
        }

        // Balanced preference: preserve Pareto-diverse trade-offs (fastest, direct, least walk).
        val winners = ArrayList<Scored>(maxResults)
        val picked = HashSet<TransitItinerary>()
        val best = deduped.first()
        val fastest = deduped.minBy { it.totalSec }

        fun tryAdd(s: Scored) {
            if (winners.size >= maxResults || s.trip in picked) return
            if (s.cost <= best.cost * MAX_DIVERSITY_COST_RATIO &&
                s.totalSec <= fastest.totalSec + MAX_DIVERSITY_EXTRA_SEC
            ) {
                winners.add(s)
                picked.add(s.trip)
            }
        }

        winners.add(best)
        picked.add(best.trip)
        tryAdd(fastest)
        tryAdd(deduped.minWith(compareBy<Scored>({ it.transfers }, { it.cost })))
        tryAdd(deduped.minWith(compareBy<Scored>({ it.walkSec }, { it.cost })))

        for (s in deduped) {
            if (winners.size >= maxResults) break
            if (s.trip !in picked) {
                winners.add(s)
                picked.add(s.trip)
            }
        }
        return winners.map { it.trip }
    }

    /** Ranks planner itineraries that include at least one ride leg ahead of Google's walk-only reply. */
    fun ridesBeforeWalk(
        walk: List<TransitItinerary>,
        planned: List<TransitItinerary>,
        routePref: Int = 0,
        maxResults: Int = 6,
    ): List<TransitItinerary> {
        val rides = planned.filter { t ->
            t.lines.isNotEmpty() || t.steps.any { it.mode != TransitMode.WALK }
        }
        return if (rides.isEmpty()) walk else rank(rides, routePref, maxResults) + walk
    }

    private fun score(trip: TransitItinerary, routePref: Int): Scored {
        val dep = trip.departureEpochSec
        val arr = trip.arrivalEpochSec
        val totalSec = if (dep != null && arr != null && arr > dep) {
            (arr - dep).toInt()
        } else {
            TransitOrder.minutesOf(trip.durationText) * 60
        }
        val walkSec = trip.steps.filter { it.mode == TransitMode.WALK }
            .sumOf { TransitOrder.minutesOf(it.durationText) * 60 }
        val rideSteps = trip.steps.filter { it.mode != TransitMode.WALK }
        val rideSec = rideSteps.sumOf { TransitOrder.minutesOf(it.durationText) * 60 }
        val waitSec = (totalSec - walkSec - rideSec).coerceAtLeast(0)
        val transfers = (rideSteps.size - 1).coerceAtLeast(0)
        val modeBias = rideSteps.minOfOrNull { modeBiasSec(it.mode) } ?: 0

        val cost = when (routePref) {
            2 -> rideSec + 1.6 * walkSec + 1.4 * waitSec + 900.0 * transfers + modeBias
            3 -> rideSec + 3.2 * walkSec + 1.4 * waitSec + 300.0 * transfers + modeBias
            else -> rideSec + 1.8 * walkSec + 1.5 * waitSec + 360.0 * transfers + modeBias
        }
        val lineSig = trip.lines.joinToString("->") { it.name.trim().uppercase() }
            .ifBlank { rideSteps.mapNotNull { it.line?.name?.trim()?.uppercase() }.joinToString("->") }

        return Scored(
            trip = trip,
            cost = cost,
            totalSec = totalSec,
            walkSec = walkSec,
            transfers = transfers,
            lineSig = lineSig,
        )
    }

    private fun closeDeparture(a: TransitItinerary, b: TransitItinerary): Boolean {
        val da = a.departureEpochSec
        val db = b.departureEpochSec
        return if (da == null && db == null) true
        else if (da == null || db == null) false
        else abs(da - db) <= DUP_DEPART_WINDOW_SEC
    }

    private fun modeBiasSec(mode: TransitMode): Int = when (mode) {
        TransitMode.SUBWAY -> -90
        TransitMode.TRAIN -> -60
        TransitMode.TRAM -> -30
        else -> 0
    }
}
