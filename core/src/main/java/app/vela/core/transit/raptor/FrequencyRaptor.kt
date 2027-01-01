package app.vela.core.transit.raptor

import app.vela.core.data.transit.Transitous
import app.vela.core.model.LatLng
import app.vela.core.model.TransitItinerary
import app.vela.core.model.TransitLine
import app.vela.core.model.TransitMode
import app.vela.core.model.TransitStep
import app.vela.core.model.TransitStopTime
import java.util.Locale
import kotlin.math.roundToInt

/**
 * Pure-JVM Multi-Criteria Frequency-RAPTOR transit router (Moovit-style) with live GPS ETA
 * override on the first boarding leg and generalized-cost Pareto diversity selection.
 */
object FrequencyRaptor {
    private const val MAX_ROUNDS = 3
    private const val MIN_LEG_DIST_M = 200
    private const val INF_COST = 1e18
    private const val INF_TIME = Int.MAX_VALUE / 4

    private const val MIN_ACCESS_EGRESS_WALK_M = 35.0
    private const val MIN_TRANSFER_WALK_M = 25.0
    private const val DIRECT_WALK_CUTOFF_SEC = 900
    private const val DIRECT_WALK_MARGIN_SEC = 120
    private const val MAX_DIVERSITY_COST_RATIO = 1.55
    private const val MAX_DIVERSITY_EXTRA_SEC = 1500

    private data class CostProfile(
        val walkWeight: Double,
        val waitWeight: Double,
        val transferPenaltySec: Int,
        val maxAccessWalkM: Double,
        val maxTransferWalkM: Double,
    )

    private fun costProfileFor(routePref: Int): CostProfile = when (routePref) {
        2 -> CostProfile(
            walkWeight = 1.6,
            waitWeight = 1.4,
            transferPenaltySec = 900,
            maxAccessWalkM = 1100.0,
            maxTransferWalkM = 350.0,
        )
        3 -> CostProfile(
            walkWeight = 3.2,
            waitWeight = 1.4,
            transferPenaltySec = 300,
            maxAccessWalkM = 550.0,
            maxTransferWalkM = 220.0,
        )
        else -> CostProfile(
            walkWeight = 1.8,
            waitWeight = 1.5,
            transferPenaltySec = 360,
            maxAccessWalkM = 950.0,
            maxTransferWalkM = 350.0,
        )
    }

    private fun modeBiasSec(mode: TransitMode): Int = when (mode) {
        TransitMode.SUBWAY -> -90
        TransitMode.TRAIN -> -60
        TransitMode.TRAM -> -30
        else -> 0
    }

    private fun allowedModes(preferModes: Set<Int>): Set<TransitMode>? {
        if (preferModes.isEmpty()) return null
        val mapped = preferModes.mapNotNull {
            when (it) {
                0 -> TransitMode.BUS
                1 -> TransitMode.SUBWAY
                2 -> TransitMode.TRAIN
                3 -> TransitMode.TRAM
                else -> null
            }
        }.toSet()
        return mapped.takeIf { it.isNotEmpty() }
    }

    private data class WaitResult(
        val waitSec: Int,
        val nominalWaitSec: Int,
        val headwaySec: Int,
        val isRealtime: Boolean,
    )

    private fun computeWait(
        network: TransitNetwork,
        patternIdx: Int,
        pat: RaptorPattern,
        boardStopIdx: Int,
        arrivalOffsetSec: Int,
        bucket: TimeBucket,
        timeMode: Int,
        round: Int,
        liveArrivals: Map<Long, IntArray>,
    ): WaitResult {
        val headwaySec = pat.profileFor(bucket).headwaySec.coerceAtLeast(120)
        val nominalWait = (headwaySec / 2).coerceIn(60, 1800)
        if (round == 1 && timeMode == 0 && liveArrivals.isNotEmpty()) {
            val etas = liveArrivals[network.liveKey(patternIdx, boardStopIdx)]
            if (etas != null) {
                for (eta in etas) {
                    if (eta >= arrivalOffsetSec) {
                        val wait = (eta - arrivalOffsetSec).coerceAtLeast(30)
                        return WaitResult(wait, nominalWait, headwaySec, isRealtime = true)
                    }
                }
            }
        }
        return WaitResult(nominalWait, nominalWait, headwaySec, isRealtime = false)
    }

    private sealed class ChainLeg {
        data class Ride(
            val patternIdx: Int,
            val lineUpper: String,
            val boardSeq: Int,
            val alightSeq: Int,
            val waitSec: Int,
            val nominalWaitSec: Int,
            val rideSec: Int,
            val headwaySec: Int,
            val isRealtime: Boolean,
        ) : ChainLeg()

        data class TransferWalk(
            val fromStopIdx: Int,
            val toStopIdx: Int,
            val walkSec: Int,
            val walkDistM: Double,
        ) : ChainLeg()
    }

    private class Label(
        val cost: Double,
        val timeSec: Int,
        val walkSec: Int,
        val walkDistM: Double,
        val stopIdx: Int,
        val prev: Label?,
        val leg: ChainLeg?,
        val usedLines: Set<String>,
        val hasRealtime: Boolean,
        val rideCount: Int,
    ) {
        fun hasLine(lineUpper: String): Boolean = lineUpper in usedLines
    }

    private data class Candidate(
        val legs: List<ChainLeg>,
        val accessStopIdx: Int,
        val accessDistM: Double,
        val accessWalkSec: Int,
        val egressStopIdx: Int,
        val egressDistM: Double,
        val egressWalkSec: Int,
        val totalCost: Double,
        val totalSec: Int,
        val totalWalkSec: Int,
        val transfers: Int,
        val hasRealtime: Boolean,
        val firstHeadwaySec: Int,
        val signature: String,
        val firstLine: String,
    )

    fun plan(
        network: TransitNetwork,
        origin: LatLng,
        destination: LatLng,
        timeMode: Int = 0,
        timeEpochSec: Long = System.currentTimeMillis() / 1000L,
        preferModes: Set<Int> = emptySet(),
        routePref: Int = 0,
        liveArrivals: Map<Long, IntArray> = emptyMap(),
        polylineProvider: ((String) -> List<LatLng>?)? = null,
        maxResults: Int = 6,
    ): List<TransitItinerary> {
        if (network.stops.isEmpty() || network.patterns.isEmpty() || maxResults <= 0) return emptyList()

        val profile = costProfileFor(routePref)
        val bucketEpoch = if (timeMode == 2 || timeMode == 3) timeEpochSec - 1800L else timeEpochSec
        val bucket = TimeBucket.fromEpochSec(bucketEpoch, network.zoneId)
        val allowed = allowedModes(preferModes)

        val accessStops = findNearbyStops(network, origin, profile.maxAccessWalkM, routePref)
        val egressStops = findNearbyStops(network, destination, profile.maxAccessWalkM, routePref)
        if (accessStops.isEmpty() || egressStops.isEmpty()) return emptyList()

        val accessMap = HashMap<Int, StopDist>(accessStops.size * 2)
        for (sd in accessStops) accessMap[sd.stopIdx] = sd
        val egressMap = HashMap<Int, StopDist>(egressStops.size * 2)
        for (sd in egressStops) egressMap[sd.stopIdx] = sd

        val eligible = BooleanArray(network.patterns.size) { pIdx ->
            val pat = network.patterns[pIdx]
            pat.stopIndices.size >= 2 && (allowed == null || pat.mode in allowed)
        }

        val candidates = ArrayList<Candidate>()

        // 1. Exact direct scan (Round 1): evaluate best (board, alight) per pattern.
        val directPatterns = HashSet<Int>()
        for (sd in accessStops) {
            for (ref in network.stopPatterns[sd.stopIdx]) {
                val pIdx = TransitNetwork.unpackPatternIdx(ref)
                if (eligible[pIdx]) directPatterns.add(pIdx)
            }
        }
        for (pIdx in directPatterns) {
            val pat = network.patterns[pIdx]
            var bestDirect: Candidate? = null
            var bestBoardSeq = -1
            var bestBoardWait: WaitResult? = null
            var bestBoardCost = INF_COST
            var bestBoardAccessWalk = 0
            var bestBoardAccessDist = 0.0
            var bestBoardRideAccum = 0
            var bestBoardStopIdx = -1

            for (seq in pat.stopIndices.indices) {
                val stopIdx = pat.stopIndices[seq]
                if (bestBoardSeq >= 0 && seq > bestBoardSeq) {
                    bestBoardRideAccum += pat.segmentTimeSec(seq - 1, bucket)
                    val egress = egressMap[stopIdx]
                    if (egress != null && isValidLeg(pat, bestBoardSeq, seq)) {
                        val eWalkSec = TransitNetwork.walkSec(egress.distM)
                        val wait = bestBoardWait!!
                        val rideSec = bestBoardRideAccum
                        val totalSec = bestBoardAccessWalk + wait.waitSec + rideSec + eWalkSec
                        val totalWalkSec = bestBoardAccessWalk + eWalkSec
                        val totalCost = bestBoardCost + rideSec + eWalkSec * profile.walkWeight
                        if (bestDirect == null || totalCost < bestDirect.totalCost) {
                            val leg = ChainLeg.Ride(
                                patternIdx = pIdx,
                                lineUpper = pat.lineUpper,
                                boardSeq = bestBoardSeq,
                                alightSeq = seq,
                                waitSec = wait.waitSec,
                                nominalWaitSec = wait.nominalWaitSec,
                                rideSec = rideSec,
                                headwaySec = wait.headwaySec,
                                isRealtime = wait.isRealtime,
                            )
                            bestDirect = Candidate(
                                legs = listOf(leg),
                                accessStopIdx = bestBoardStopIdx,
                                accessDistM = bestBoardAccessDist,
                                accessWalkSec = bestBoardAccessWalk,
                                egressStopIdx = stopIdx,
                                egressDistM = egress.distM,
                                egressWalkSec = eWalkSec,
                                totalCost = totalCost,
                                totalSec = totalSec,
                                totalWalkSec = totalWalkSec,
                                transfers = 0,
                                hasRealtime = wait.isRealtime,
                                firstHeadwaySec = wait.headwaySec,
                                signature = pat.lineUpper,
                                firstLine = pat.lineUpper,
                            )
                        }
                    }
                }
                val access = accessMap[stopIdx]
                if (access != null) {
                    val aWalkSec = TransitNetwork.walkSec(access.distM)
                    val wait = computeWait(network, pIdx, pat, stopIdx, aWalkSec, bucket, timeMode, 1, liveArrivals)
                    val bCost = aWalkSec * profile.walkWeight + wait.waitSec * profile.waitWeight + modeBiasSec(pat.mode)
                    val stayCost = if (bestBoardSeq >= 0) bestBoardCost + bestBoardRideAccum else INF_COST
                    if (bestBoardSeq < 0 || bCost < stayCost) {
                        bestBoardSeq = seq
                        bestBoardWait = wait
                        bestBoardCost = bCost
                        bestBoardAccessWalk = aWalkSec
                        bestBoardAccessDist = access.distM
                        bestBoardRideAccum = 0
                        bestBoardStopIdx = stopIdx
                    }
                }
            }
            if (bestDirect != null) candidates.add(bestDirect)
        }

        // 2. Multi-round Frequency-RAPTOR (Rounds 1..3) for 1-transfer and 2-transfer options.
        val stopCount = network.stops.size
        val bestGlobalCost = DoubleArray(stopCount) { INF_COST }
        val bestGlobalTime = IntArray(stopCount) { INF_TIME }
        var prevCostLabels = arrayOfNulls<Label>(stopCount)
        var prevTimeLabels = arrayOfNulls<Label>(stopCount)
        val marked = BooleanArray(stopCount)
        var markedList = ArrayList<Int>(accessStops.size)

        for (sd in accessStops) {
            val wSec = TransitNetwork.walkSec(sd.distM)
            val l = Label(
                cost = wSec * profile.walkWeight,
                timeSec = wSec,
                walkSec = wSec,
                walkDistM = sd.distM,
                stopIdx = sd.stopIdx,
                prev = null,
                leg = null,
                usedLines = emptySet(),
                hasRealtime = false,
                rideCount = 0,
            )
            prevCostLabels[sd.stopIdx] = l
            prevTimeLabels[sd.stopIdx] = l
            bestGlobalCost[sd.stopIdx] = l.cost
            bestGlobalTime[sd.stopIdx] = l.timeSec
            if (!marked[sd.stopIdx]) {
                marked[sd.stopIdx] = true
                markedList.add(sd.stopIdx)
            }
        }

        for (round in 1..MAX_ROUNDS) {
            if (markedList.isEmpty()) break
            val touched = HashMap<Int, Int>() // patternIdx -> earliest marked seq
            for (stopIdx in markedList) {
                for (ref in network.stopPatterns[stopIdx]) {
                    val pIdx = TransitNetwork.unpackPatternIdx(ref)
                    if (!eligible[pIdx]) continue
                    val seq = TransitNetwork.unpackSeq(ref)
                    val cur = touched[pIdx]
                    if (cur == null || seq < cur) {
                        touched[pIdx] = seq
                    }
                }
            }

            val rideCostLabels = arrayOfNulls<Label>(stopCount)
            val rideTimeLabels = arrayOfNulls<Label>(stopCount)
            val rideImproved = BooleanArray(stopCount)
            val rideImprovedList = ArrayList<Int>()

            for ((pIdx, startSeq) in touched) {
                val pat = network.patterns[pIdx]
                scanPattern(
                    network = network,
                    pIdx = pIdx,
                    pat = pat,
                    startSeq = startSeq,
                    bucket = bucket,
                    timeMode = timeMode,
                    round = round,
                    profile = profile,
                    liveArrivals = liveArrivals,
                    prevLabels = prevCostLabels,
                    marked = marked,
                    outLabels = rideCostLabels,
                    bestGlobalCost = bestGlobalCost,
                    bestGlobalTime = bestGlobalTime,
                    optimizeTime = false,
                    egressMap = egressMap,
                    rideImproved = rideImproved,
                    rideImprovedList = rideImprovedList,
                    candidates = candidates,
                )
                scanPattern(
                    network = network,
                    pIdx = pIdx,
                    pat = pat,
                    startSeq = startSeq,
                    bucket = bucket,
                    timeMode = timeMode,
                    round = round,
                    profile = profile,
                    liveArrivals = liveArrivals,
                    prevLabels = prevTimeLabels,
                    marked = marked,
                    outLabels = rideTimeLabels,
                    bestGlobalCost = bestGlobalCost,
                    bestGlobalTime = bestGlobalTime,
                    optimizeTime = true,
                    egressMap = egressMap,
                    rideImproved = rideImproved,
                    rideImprovedList = rideImprovedList,
                    candidates = candidates,
                )
            }

            if (round >= MAX_ROUNDS || rideImprovedList.isEmpty()) break

            val nextCostLabels = arrayOfNulls<Label>(stopCount)
            val nextTimeLabels = arrayOfNulls<Label>(stopCount)
            val nextMarked = BooleanArray(stopCount)
            val nextMarkedList = ArrayList<Int>()

            fun offerBoardable(label: Label, target: Array<Label?>, isTimeTrack: Boolean) {
                val s = label.stopIdx
                val existing = target[s]
                val better = if (existing == null) {
                    true
                } else if (isTimeTrack) {
                    label.timeSec < existing.timeSec ||
                        (label.timeSec == existing.timeSec && label.cost < existing.cost)
                } else {
                    label.cost < existing.cost
                }
                if (better) {
                    target[s] = label
                    if (!nextMarked[s]) {
                        nextMarked[s] = true
                        nextMarkedList.add(s)
                    }
                }
            }

            for (s in rideImprovedList) {
                val rCost = rideCostLabels[s]
                if (rCost != null) {
                    // Same-stop transfer incurs transferPenaltySec without walking.
                    val sameStop = Label(
                        cost = rCost.cost + profile.transferPenaltySec,
                        timeSec = rCost.timeSec,
                        walkSec = rCost.walkSec,
                        walkDistM = rCost.walkDistM,
                        stopIdx = s,
                        prev = rCost,
                        leg = null,
                        usedLines = rCost.usedLines,
                        hasRealtime = rCost.hasRealtime,
                        rideCount = rCost.rideCount,
                    )
                    offerBoardable(sameStop, nextCostLabels, isTimeTrack = false)
                    for (ft in network.transfersFrom(s, profile.maxTransferWalkM)) {
                        val walked = Label(
                            cost = rCost.cost + ft.walkSec * profile.walkWeight + profile.transferPenaltySec,
                            timeSec = rCost.timeSec + ft.walkSec,
                            walkSec = rCost.walkSec + ft.walkSec,
                            walkDistM = rCost.walkDistM + ft.distM,
                            stopIdx = ft.toStopIdx,
                            prev = rCost,
                            leg = ChainLeg.TransferWalk(s, ft.toStopIdx, ft.walkSec, ft.distM),
                            usedLines = rCost.usedLines,
                            hasRealtime = rCost.hasRealtime,
                            rideCount = rCost.rideCount,
                        )
                        offerBoardable(walked, nextCostLabels, isTimeTrack = false)
                    }
                }
                val rTime = rideTimeLabels[s]
                if (rTime != null) {
                    val sameStop = Label(
                        cost = rTime.cost + profile.transferPenaltySec,
                        timeSec = rTime.timeSec,
                        walkSec = rTime.walkSec,
                        walkDistM = rTime.walkDistM,
                        stopIdx = s,
                        prev = rTime,
                        leg = null,
                        usedLines = rTime.usedLines,
                        hasRealtime = rTime.hasRealtime,
                        rideCount = rTime.rideCount,
                    )
                    offerBoardable(sameStop, nextTimeLabels, isTimeTrack = true)
                    for (ft in network.transfersFrom(s, profile.maxTransferWalkM)) {
                        val walked = Label(
                            cost = rTime.cost + ft.walkSec * profile.walkWeight + profile.transferPenaltySec,
                            timeSec = rTime.timeSec + ft.walkSec,
                            walkSec = rTime.walkSec + ft.walkSec,
                            walkDistM = rTime.walkDistM + ft.distM,
                            stopIdx = ft.toStopIdx,
                            prev = rTime,
                            leg = ChainLeg.TransferWalk(s, ft.toStopIdx, ft.walkSec, ft.distM),
                            usedLines = rTime.usedLines,
                            hasRealtime = rTime.hasRealtime,
                            rideCount = rTime.rideCount,
                        )
                        offerBoardable(walked, nextTimeLabels, isTimeTrack = true)
                    }
                }
            }

            prevCostLabels = nextCostLabels
            prevTimeLabels = nextTimeLabels
            marked.fill(false)
            for (s in nextMarkedList) marked[s] = true
            markedList = nextMarkedList
        }

        if (candidates.isEmpty()) return emptyList()

        // 3. Direct-walk sanity filter.
        val directWalkSec = TransitNetwork.walkSec(
            TransitGeometry.distMeters(origin.lat, origin.lng, destination.lat, destination.lng),
        )
        val filtered = if (directWalkSec <= DIRECT_WALK_CUTOFF_SEC) {
            val kept = candidates.filter { it.totalSec < directWalkSec - DIRECT_WALK_MARGIN_SEC }
            if (kept.isNotEmpty()) kept else candidates
        } else {
            candidates
        }

        // 4. Collapse duplicate line sequences, keeping lowest cost (tie-break: live ETA, faster).
        val dedupedMap = HashMap<String, Candidate>(filtered.size)
        for (cand in filtered) {
            val prev = dedupedMap[cand.signature]
            if (prev == null || isBetterCandidate(cand, prev)) {
                dedupedMap[cand.signature] = cand
            }
        }
        val sorted = dedupedMap.values.sortedWith(
            compareBy<Candidate>({ it.totalCost }, { if (it.hasRealtime) 0 else 1 }, { it.totalSec }),
        )
        if (sorted.isEmpty()) return emptyList()

        // 5. Pareto diversity selection for balanced preference (routePref == 0).
        val winners = if (routePref == 0) {
            selectDiverseWinners(sorted, maxResults)
        } else {
            sorted.take(maxResults)
        }

        return winners.map { cand ->
            buildItinerary(
                network = network,
                origin = origin,
                destination = destination,
                cand = cand,
                timeMode = timeMode,
                timeEpochSec = timeEpochSec,
                polylineProvider = polylineProvider,
            )
        }
    }

    private fun scanPattern(
        network: TransitNetwork,
        pIdx: Int,
        pat: RaptorPattern,
        startSeq: Int,
        bucket: TimeBucket,
        timeMode: Int,
        round: Int,
        profile: CostProfile,
        liveArrivals: Map<Long, IntArray>,
        prevLabels: Array<Label?>,
        marked: BooleanArray,
        outLabels: Array<Label?>,
        bestGlobalCost: DoubleArray,
        bestGlobalTime: IntArray,
        optimizeTime: Boolean,
        egressMap: Map<Int, StopDist>,
        rideImproved: BooleanArray,
        rideImprovedList: ArrayList<Int>,
        candidates: ArrayList<Candidate>,
    ) {
        var activePrev: Label? = null
        var activeBoardSeq = -1
        var activeWait: WaitResult? = null
        var activeRideAccumSec = 0
        val bias = modeBiasSec(pat.mode)

        for (seq in startSeq until pat.stopIndices.size) {
            val stopIdx = pat.stopIndices[seq]
            val prevAtBoard = activePrev
            val wait = activeWait
            if (prevAtBoard != null && wait != null && seq > activeBoardSeq) {
                activeRideAccumSec += pat.segmentTimeSec(seq - 1, bucket)
                if (isValidLeg(pat, activeBoardSeq, seq) && !prevAtBoard.hasLine(pat.lineUpper)) {
                    val newCost = prevAtBoard.cost + wait.waitSec * profile.waitWeight + activeRideAccumSec + bias
                    val newTime = prevAtBoard.timeSec + wait.waitSec + activeRideAccumSec
                    val improvesGlobal = if (optimizeTime) {
                        newTime < bestGlobalTime[stopIdx]
                    } else {
                        newCost < bestGlobalCost[stopIdx]
                    }
                    val curRound = outLabels[stopIdx]
                    val improvesRound = curRound == null || if (optimizeTime) {
                        newTime < curRound.timeSec || (newTime == curRound.timeSec && newCost < curRound.cost)
                    } else {
                        newCost < curRound.cost
                    }
                    if (improvesGlobal && improvesRound) {
                        if (optimizeTime) bestGlobalTime[stopIdx] = newTime else bestGlobalCost[stopIdx] = newCost
                        val leg = ChainLeg.Ride(
                            patternIdx = pIdx,
                            lineUpper = pat.lineUpper,
                            boardSeq = activeBoardSeq,
                            alightSeq = seq,
                            waitSec = wait.waitSec,
                            nominalWaitSec = wait.nominalWaitSec,
                            rideSec = activeRideAccumSec,
                            headwaySec = wait.headwaySec,
                            isRealtime = wait.isRealtime,
                        )
                        val label = Label(
                            cost = newCost,
                            timeSec = newTime,
                            walkSec = prevAtBoard.walkSec,
                            walkDistM = prevAtBoard.walkDistM,
                            stopIdx = stopIdx,
                            prev = prevAtBoard,
                            leg = leg,
                            usedLines = prevAtBoard.usedLines + pat.lineUpper,
                            hasRealtime = prevAtBoard.hasRealtime || wait.isRealtime,
                            rideCount = prevAtBoard.rideCount + 1,
                        )
                        outLabels[stopIdx] = label
                        if (!rideImproved[stopIdx]) {
                            rideImproved[stopIdx] = true
                            rideImprovedList.add(stopIdx)
                        }
                        if (round >= 2) {
                            val egress = egressMap[stopIdx]
                            if (egress != null) {
                                buildCandidate(network, label, egress, profile)?.let(candidates::add)
                            }
                        }
                    }
                }
            }

            if (marked[stopIdx]) {
                val candPrev = prevLabels[stopIdx]
                if (candPrev != null && !candPrev.hasLine(pat.lineUpper)) {
                    val candWait = computeWait(network, pIdx, pat, stopIdx, candPrev.timeSec, bucket, timeMode, round, liveArrivals)
                    val curActive = activePrev
                    val curWait = activeWait
                    val replace = if (curActive == null || curWait == null) {
                        true
                    } else if (optimizeTime) {
                        candPrev.timeSec + candWait.waitSec < curActive.timeSec + curWait.waitSec + activeRideAccumSec
                    } else {
                        val candBoardCost = candPrev.cost + candWait.waitSec * profile.waitWeight + bias
                        val stayCost = curActive.cost + curWait.waitSec * profile.waitWeight + activeRideAccumSec + bias
                        candBoardCost < stayCost
                    }
                    if (replace) {
                        activePrev = candPrev
                        activeBoardSeq = seq
                        activeWait = candWait
                        activeRideAccumSec = 0
                    }
                }
            }
        }
    }

    private fun buildCandidate(
        network: TransitNetwork,
        endLabel: Label,
        egress: StopDist,
        profile: CostProfile,
    ): Candidate? {
        val revLegs = ArrayList<ChainLeg>(5)
        var cur: Label? = endLabel
        var firstAccessStopIdx = endLabel.stopIdx
        var firstAccessDistM = 0.0
        var firstAccessWalkSec = 0
        while (cur != null) {
            cur.leg?.let(revLegs::add)
            if (cur.prev == null) {
                firstAccessStopIdx = cur.stopIdx
                firstAccessDistM = cur.walkDistM
                firstAccessWalkSec = cur.walkSec
            }
            cur = cur.prev
        }
        val legs = revLegs.asReversed()
        val rideLegs = legs.filterIsInstance<ChainLeg.Ride>()
        if (rideLegs.isEmpty()) return null
        if (rideLegs.map { it.lineUpper }.distinct().size != rideLegs.size) return null

        val eWalkSec = TransitNetwork.walkSec(egress.distM)
        val totalSec = endLabel.timeSec + eWalkSec
        val totalWalkSec = endLabel.walkSec + eWalkSec
        val totalCost = endLabel.cost + eWalkSec * profile.walkWeight
        val firstRide = rideLegs.first()
        val signature = rideLegs.joinToString("->") { it.lineUpper }
        return Candidate(
            legs = legs,
            accessStopIdx = firstAccessStopIdx,
            accessDistM = firstAccessDistM,
            accessWalkSec = firstAccessWalkSec,
            egressStopIdx = egress.stopIdx,
            egressDistM = egress.distM,
            egressWalkSec = eWalkSec,
            totalCost = totalCost,
            totalSec = totalSec,
            totalWalkSec = totalWalkSec,
            transfers = rideLegs.size - 1,
            hasRealtime = endLabel.hasRealtime,
            firstHeadwaySec = firstRide.headwaySec,
            signature = signature,
            firstLine = firstRide.lineUpper,
        )
    }

    private fun findNearbyStops(
        network: TransitNetwork,
        point: LatLng,
        primaryRadiusM: Double,
        routePref: Int,
    ): List<StopDist> {
        var found = network.stopsWithin(point.lat, point.lng, primaryRadiusM)
        if (found.isEmpty() && routePref == 3 && primaryRadiusM < 950.0) {
            found = network.stopsWithin(point.lat, point.lng, 950.0)
        }
        if (found.isEmpty() && primaryRadiusM < 1300.0) {
            found = network.stopsWithin(point.lat, point.lng, 1300.0)
        }
        return found
    }

    private fun isValidLeg(pat: RaptorPattern, boardSeq: Int, alightSeq: Int): Boolean =
        alightSeq > boardSeq &&
            (pat.cumDistM[alightSeq] - pat.cumDistM[boardSeq] >= MIN_LEG_DIST_M || alightSeq - boardSeq >= 2)

    private fun isBetterCandidate(a: Candidate, b: Candidate): Boolean = when {
        a.totalCost != b.totalCost -> a.totalCost < b.totalCost
        a.hasRealtime != b.hasRealtime -> a.hasRealtime
        else -> a.totalSec < b.totalSec
    }

    private fun selectDiverseWinners(sorted: List<Candidate>, maxResults: Int): List<Candidate> {
        val winners = ArrayList<Candidate>(maxResults)
        val pickedSigs = HashSet<String>()
        val best = sorted.first()
        val fastest = sorted.minBy { it.totalSec }

        fun tryAdd(cand: Candidate) {
            if (winners.size >= maxResults || cand.signature in pickedSigs) return
            if (cand.totalCost <= best.totalCost * MAX_DIVERSITY_COST_RATIO &&
                cand.totalSec <= fastest.totalSec + MAX_DIVERSITY_EXTRA_SEC
            ) {
                winners.add(cand)
                pickedSigs.add(cand.signature)
            }
        }

        winners.add(best)
        pickedSigs.add(best.signature)
        tryAdd(fastest)
        tryAdd(sorted.minWith(compareBy<Candidate>({ it.transfers }, { it.totalCost })))
        tryAdd(sorted.minWith(compareBy<Candidate>({ it.totalWalkSec }, { it.totalCost })))

        val usedFirstLines = winners.mapTo(HashSet()) { it.firstLine }
        for (cand in sorted) {
            if (winners.size >= maxResults) break
            if (cand.signature !in pickedSigs && cand.firstLine !in usedFirstLines) {
                winners.add(cand)
                pickedSigs.add(cand.signature)
                usedFirstLines.add(cand.firstLine)
            }
        }
        for (cand in sorted) {
            if (winners.size >= maxResults) break
            if (cand.signature !in pickedSigs) {
                winners.add(cand)
                pickedSigs.add(cand.signature)
            }
        }
        return winners
    }

    private fun buildItinerary(
        network: TransitNetwork,
        origin: LatLng,
        destination: LatLng,
        cand: Candidate,
        timeMode: Int,
        timeEpochSec: Long,
        polylineProvider: ((String) -> List<LatLng>?)?,
    ): TransitItinerary {
        val zoneStr = network.zoneId.id
        val depEpoch = if (timeMode == 2 || timeMode == 3) timeEpochSec - cand.totalSec else timeEpochSec
        val arrEpoch = depEpoch + cand.totalSec

        var cursorEpoch = depEpoch
        val steps = ArrayList<TransitStep>(cand.legs.size + 2)
        val lines = ArrayList<TransitLine>(3)
        var agency: String? = null

        val accessStop = network.stops[cand.accessStopIdx]
        if (cand.accessDistM >= MIN_ACCESS_EGRESS_WALK_M) {
            steps.add(
                TransitStep(
                    mode = TransitMode.WALK,
                    durationText = Transitous.durationText(cand.accessWalkSec.toLong()),
                    distanceText = formatWalkDistance(cand.accessDistM),
                    walkFrom = origin,
                    walkTo = LatLng(accessStop.lat, accessStop.lng),
                ),
            )
        }
        cursorEpoch += cand.accessWalkSec

        for (leg in cand.legs) {
            when (leg) {
                is ChainLeg.TransferWalk -> {
                    val fromStop = network.stops[leg.fromStopIdx]
                    val toStop = network.stops[leg.toStopIdx]
                    if (leg.walkDistM >= MIN_TRANSFER_WALK_M) {
                        steps.add(
                            TransitStep(
                                mode = TransitMode.WALK,
                                durationText = Transitous.durationText(leg.walkSec.toLong()),
                                distanceText = formatWalkDistance(leg.walkDistM),
                                walkFrom = LatLng(fromStop.lat, fromStop.lng),
                                walkTo = LatLng(toStop.lat, toStop.lng),
                            ),
                        )
                    }
                    cursorEpoch += leg.walkSec
                }
                is ChainLeg.Ride -> {
                    val pat = network.patterns[leg.patternIdx]
                    val boardEpoch = cursorEpoch + leg.waitSec
                    val alightEpoch = boardEpoch + leg.rideSec
                    val schedBoardEpoch = cursorEpoch + leg.nominalWaitSec
                    val showLiveDiff = leg.isRealtime && kotlin.math.abs(leg.waitSec - leg.nominalWaitSec) >= 60

                    val line = TransitLine(
                        name = pat.line,
                        mode = pat.mode,
                        colorHex = pat.colorHex,
                        textColorHex = "#FFFFFF",
                    )
                    lines.add(line)
                    if (agency == null) {
                        agency = pat.agency.ifBlank { network.agency }.ifBlank { null }
                    }

                    val boardStopObj = network.stops[pat.stopIndices[leg.boardSeq]]
                    val alightStopObj = network.stops[pat.stopIndices[leg.alightSeq]]
                    val boardTimeText = Transitous.clockText(boardEpoch, zoneStr)
                    val alightTimeText = Transitous.clockText(alightEpoch, zoneStr)

                    val intermediates = ArrayList<TransitStopTime>((leg.alightSeq - leg.boardSeq - 1).coerceAtLeast(0))
                    val totalSegDist = (pat.cumDistM[leg.alightSeq] - pat.cumDistM[leg.boardSeq]).coerceAtLeast(1)
                    for (s in leg.boardSeq + 1 until leg.alightSeq) {
                        val st = network.stops[pat.stopIndices[s]]
                        val frac = ((pat.cumDistM[s] - pat.cumDistM[leg.boardSeq]).toDouble() / totalSegDist).coerceIn(0.0, 1.0)
                        val stEpoch = boardEpoch + (leg.rideSec * frac).roundToInt()
                        intermediates.add(
                            TransitStopTime(
                                name = st.name,
                                code = st.id.substringAfter(':', st.id),
                                timeText = Transitous.clockText(stEpoch, zoneStr),
                                location = LatLng(st.lat, st.lng),
                            ),
                        )
                    }

                    val slicedPath = polylineProvider?.invoke(pat.variantId)?.let { full ->
                        TransitGeometry.slicePolyline(
                            full,
                            pat.cumDistM[leg.boardSeq].toDouble(),
                            pat.cumDistM[leg.alightSeq].toDouble(),
                        ).takeIf { it.size >= 2 }
                    }

                    steps.add(
                        TransitStep(
                            mode = pat.mode,
                            durationText = Transitous.durationText(leg.rideSec.toLong()),
                            line = line,
                            departText = boardTimeText,
                            arriveText = alightTimeText,
                            headsign = pat.headsign.ifBlank { null },
                            boardStop = TransitStopTime(
                                name = boardStopObj.name,
                                code = boardStopObj.id.substringAfter(':', boardStopObj.id),
                                timeText = boardTimeText,
                                scheduledText = if (showLiveDiff) Transitous.clockText(schedBoardEpoch, zoneStr) else null,
                                location = LatLng(boardStopObj.lat, boardStopObj.lng),
                                delayMin = if (leg.isRealtime) ((leg.waitSec - leg.nominalWaitSec) / 60) else null,
                            ),
                            alightStop = TransitStopTime(
                                name = alightStopObj.name,
                                code = alightStopObj.id.substringAfter(':', alightStopObj.id),
                                timeText = alightTimeText,
                                location = LatLng(alightStopObj.lat, alightStopObj.lng),
                            ),
                            numStops = leg.alightSeq - leg.boardSeq,
                            intermediateStops = intermediates,
                            path = slicedPath,
                        ),
                    )
                    cursorEpoch = alightEpoch
                }
            }
        }

        val egressStop = network.stops[cand.egressStopIdx]
        if (cand.egressDistM >= MIN_ACCESS_EGRESS_WALK_M) {
            steps.add(
                TransitStep(
                    mode = TransitMode.WALK,
                    durationText = Transitous.durationText(cand.egressWalkSec.toLong()),
                    distanceText = formatWalkDistance(cand.egressDistM),
                    walkFrom = LatLng(egressStop.lat, egressStop.lng),
                    walkTo = destination,
                ),
            )
        }

        val freqMin = ((cand.firstHeadwaySec + 30) / 60).coerceAtLeast(1)
        return TransitItinerary(
            departureEpochSec = depEpoch,
            arrivalEpochSec = arrEpoch,
            departureText = Transitous.clockText(depEpoch, zoneStr),
            arrivalText = Transitous.clockText(arrEpoch, zoneStr),
            durationText = Transitous.durationText(cand.totalSec.toLong()),
            agency = agency,
            frequencyText = "$freqMin min",
            lines = lines,
            steps = steps,
        )
    }

    private fun formatWalkDistance(distM: Double): String {
        val streetM = distM * 1.25
        return if (streetM < 950.0) {
            val rounded = ((streetM / 10.0).roundToInt() * 10).coerceAtLeast(10)
            "$rounded m"
        } else {
            String.format(Locale.US, "%.1f km", streetM / 1000.0)
        }
    }
}
