package dev.nightjar.mast.detection.analyzers.positioning_disagreement

import dev.nightjar.mast.core.api.analyzer.Analyzer
import dev.nightjar.mast.core.api.analyzer.AnalyzerStep
import dev.nightjar.mast.core.api.analyzer.descriptor.AnalyzerDescriptor
import dev.nightjar.mast.core.api.finding.FindingFormatArg
import dev.nightjar.mast.core.api.model.detection.Finding
import dev.nightjar.mast.core.api.model.detection.IncidentType
import dev.nightjar.mast.core.api.model.detection.RawSeverity
import dev.nightjar.mast.core.api.model.detection.SignalClass
import dev.nightjar.mast.core.api.model.detection.SimContext
import dev.nightjar.mast.dal.api.capability.CapabilityId
import dev.nightjar.mast.dal.api.plugin.CORE_API_LEVEL
import dev.nightjar.mast.dal.api.plugin.PluginMeta
import dev.nightjar.mast.detection.analyzers.common.AnalyzerSupport
import dev.nightjar.mast.detection.analyzers.location_mismatch.LocationMismatchAnalyzer
import dev.nightjar.mast.detection.analyzers.positioning_disagreement.PositioningDisagreementState.Companion.NONE
import nightjar.contract.v1.Confidence
import nightjar.contract.v1.LocationRequest
import nightjar.contract.v1.NormalizedEvent
import nightjar.contract.v1.PositionObserved
import nightjar.contract.v1.Source
import kotlin.math.asin
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToLong
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Compares the network (cell) position of the phone with an independent reference position: the
 * satellite (GNSS) fix, or a Wi-Fi fix when no satellite fix is near in time. It uses only the
 * fixes that the phone already has and never asks for a location.
 *
 * - A pair is one network fix and one reference fix at most [PAIR_GAP_NS] apart. Each network
 *   fix is used in one pair only.
 * - A pair disagrees when the great-circle distance is more than
 *   max([MIN_DISAGREEMENT_M], 3 x (accuracy 1 + accuracy 2)).
 * - Two disagreeing pairs in a row, at most [STREAK_WINDOW_NS] apart, give
 *   [REASON_DISAGREEMENT] and open a disagreement. A pair that agrees closes it, and so do
 *   [OPEN_IDLE_NS] without a disagreeing pair.
 * - A location delivery to the network ([LocationRequest] from a non-framework source) while a
 *   disagreement is open gives [REASON_NFW_CONTEXT] once, with the same cluster key, so it joins
 *   the same incident.
 *
 * Fixes that are not usable are skipped and counted: not valid, an unknown or fused provider, a
 * position out of range or at 0,0, an accuracy of 0 (unknown), a reference fix (satellite or
 * Wi-Fi) less precise than [REFERENCE_MAX_ACCURACY_M] (tunnels and indoors), a network fix less
 * precise than [NETWORK_MAX_ACCURACY_M], or an event confidence below MEDIUM.
 *
 * A time jump backwards forgets the fixes and the open disagreement. The descriptor makes the
 * analyzer quiet during an emergency call; the runner applies that.
 */
internal class PositioningDisagreementAnalyzer : Analyzer {
    override val meta: PluginMeta = PluginMeta(
        id = ID,
        version = VERSION,
        apiLevels = CORE_API_LEVEL..CORE_API_LEVEL,
        requires = setOf(CapabilityId("obs.loc.position")),
        provides = emptySet(),
    )

    override val descriptor: AnalyzerDescriptor get() = LocationMismatchAnalyzer.DESCRIPTOR

    override fun initialState(): ByteArray = PositioningDisagreementState().encode()

    override fun onEvent(event: NormalizedEvent, ctx: SimContext, state: ByteArray, nowNs: Long): AnalyzerStep {
        val position = event.position_observed
        val request = event.location_request
        if (position == null && request == null) return AnalyzerStep.unchanged(state)
        val now = event.ts_elapsed_ns
        val decoded = PositioningDisagreementState.decode(state)
        val jumped = decoded.lastNs != NONE && now < decoded.lastNs
        val old = expire(if (jumped) PositioningDisagreementState(skipped = decoded.skipped) else decoded, now).copy(lastNs = now)
        return when {
            position != null -> onPosition(old, position, event, ctx)
            request != null -> onRequest(old, request, event, ctx)
            else -> AnalyzerStep(old.encode())
        }
    }

    override fun onTick(ctx: SimContext, state: ByteArray, nowNs: Long): AnalyzerStep {
        val old = PositioningDisagreementState.decode(state)
        val next = expire(old, nowNs)
        return if (next == old) AnalyzerStep.unchanged(state) else AnalyzerStep(next.encode())
    }

    // [expire] tests both windows with a strict "older than", so each ends one ns after its length.
    override fun nextDeadlineNs(state: ByteArray, nowNs: Long): Long? {
        val s = try {
            PositioningDisagreementState.decode(state)
        } catch (e: Exception) {
            return null
        }
        val openEnd = if (s.isOpen) AnalyzerSupport.saturatingAdd(s.openLastFarNs, OPEN_IDLE_NS + 1) else null
        val streakEnd = if (s.farNs != NONE) AnalyzerSupport.saturatingAdd(s.farNs, STREAK_WINDOW_NS + 1) else null
        return listOfNotNull(openEnd, streakEnd).minOrNull()
    }

    /** Closes an open disagreement and ends a streak that are too old at [now]. */
    private fun expire(s: PositioningDisagreementState, now: Long): PositioningDisagreementState {
        var next = s
        if (next.isOpen && AnalyzerSupport.saturatingSub(now, next.openLastFarNs) > OPEN_IDLE_NS) {
            next = next.copy(openSeqs = emptyList(), openLastFarNs = NONE, contextSent = false)
        }
        if (next.farNs != NONE && AnalyzerSupport.saturatingSub(now, next.farNs) > STREAK_WINDOW_NS) {
            next = next.copy(farNs = NONE, farSeqs = emptyList())
        }
        return next
    }

    private fun skip(s: PositioningDisagreementState): AnalyzerStep =
        AnalyzerStep(s.copy(skipped = AnalyzerSupport.saturatingAdd(s.skipped, 1)).encode())

    private fun onPosition(old: PositioningDisagreementState, position: PositionObserved, event: NormalizedEvent, ctx: SimContext): AnalyzerStep {
        if (AnalyzerSupport.rank(event.confidence) < AnalyzerSupport.RANK_MEDIUM) return skip(old)
        val accuracy = position.accuracy_m
        if (!position.valid || !validPosition(position.lat_e7, position.lon_e7) || accuracy <= 0) return skip(old)
        val fix = Fix(
            latE7 = position.lat_e7,
            lonE7 = position.lon_e7,
            accuracyM = accuracy,
            atNs = event.ts_elapsed_ns,
            seq = event.seq,
            medium = event.confidence != Confidence.CONFIDENCE_HIGH,
        )
        val next = when (position.provider) {
            PositionObserved.Provider.PROVIDER_GNSS ->
                if (accuracy > REFERENCE_MAX_ACCURACY_M) return skip(old) else old.copy(gnss = fix)
            PositionObserved.Provider.PROVIDER_WIFI ->
                if (accuracy > REFERENCE_MAX_ACCURACY_M) return skip(old) else old.copy(wifi = fix)
            PositionObserved.Provider.PROVIDER_NETWORK_LPP ->
                if (accuracy > NETWORK_MAX_ACCURACY_M) return skip(old) else old.copy(network = fix, networkPaired = false)
            // A fused fix mixes the network and the satellites, so it is not independent.
            PositionObserved.Provider.PROVIDER_FUSED, PositionObserved.Provider.PROVIDER_UNSPECIFIED -> return skip(old)
        }
        return pair(next, event, ctx)
    }

    /** Pairs the unpaired network fix with the reference fix nearest in time, when there is one. */
    private fun pair(s: PositioningDisagreementState, event: NormalizedEvent, ctx: SimContext): AnalyzerStep {
        val net = s.network
        if (net == null || s.networkPaired) return AnalyzerStep(s.encode())
        val gnss = s.gnss?.takeIf { near(it, net) }
        val reference = gnss ?: s.wifi?.takeIf { near(it, net) } ?: return AnalyzerStep(s.encode())
        val referenceName = if (gnss != null) REFERENCE_GNSS else REFERENCE_WIFI
        val now = event.ts_elapsed_ns
        val distance = distanceM(net.latE7, net.lonE7, reference.latE7, reference.lonE7)
        val limit = max(MIN_DISAGREEMENT_M, ACCURACY_FACTOR * (net.accuracyM.toDouble() + reference.accuracyM.toDouble()))
        val pairSeqs = listOf(net.seq, reference.seq)
        val paired = s.copy(networkPaired = true)
        if (distance <= limit) {
            return AnalyzerStep(paired.copy(farNs = NONE, farSeqs = emptyList(), openSeqs = emptyList(), openLastFarNs = NONE, contextSent = false).encode())
        }
        if (paired.isOpen) {
            return AnalyzerStep(paired.copy(farNs = now, farSeqs = pairSeqs, openLastFarNs = now).encode())
        }
        val streak = paired.farNs != NONE && AnalyzerSupport.saturatingSub(now, paired.farNs) in 0..STREAK_WINDOW_NS
        if (!streak) return AnalyzerStep(paired.copy(farNs = now, farSeqs = pairSeqs).encode())
        val evidence = (paired.farSeqs + pairSeqs).distinct().sorted()
        val confidence = if (net.medium || reference.medium) Confidence.CONFIDENCE_MEDIUM else Confidence.CONFIDENCE_HIGH
        val finding = finding(
            reason = REASON_DISAGREEMENT,
            evidence = evidence,
            confidence = confidence,
            event = event,
            ctx = ctx,
            tags = listOf("$ID.reference.$referenceName"),
            formatArgs = listOf(
                FindingFormatArg.Count(distance.roundToLong().coerceIn(0L, FindingFormatArg.MAX_PLAIN_NUMBER)),
                FindingFormatArg.Token(referenceName),
            ),
        )
        val next = paired.copy(farNs = now, farSeqs = pairSeqs, openSeqs = evidence, openLastFarNs = now, contextSent = false)
        return AnalyzerStep(next.encode(), listOf(finding))
    }

    private fun onRequest(old: PositioningDisagreementState, request: LocationRequest, event: NormalizedEvent, ctx: SimContext): AnalyzerStep {
        if (AnalyzerSupport.rank(event.confidence) < AnalyzerSupport.RANK_MEDIUM) return AnalyzerStep(old.encode())
        if (!isNetworkDelivery(request, event) || !old.isOpen || old.contextSent) return AnalyzerStep(old.encode())
        val evidence = (old.openSeqs + event.seq).distinct().sorted()
        val confidence = if (event.confidence == Confidence.CONFIDENCE_HIGH) Confidence.CONFIDENCE_HIGH else Confidence.CONFIDENCE_MEDIUM
        val finding = finding(REASON_NFW_CONTEXT, evidence, confidence, event, ctx, emptyList(), emptyList(), clusterSeq = old.openSeqs.first())
        return AnalyzerStep(old.copy(contextSent = true).encode(), listOf(finding))
    }

    /** True for a location delivery to the network that is not an emergency delivery. */
    private fun isNetworkDelivery(request: LocationRequest, event: NormalizedEvent): Boolean {
        val nfw = request.protocol == LocationRequest.Protocol.PROTOCOL_NFW_UNSPECIFIED || event.source == Source.SOURCE_NFW
        val local = request.requestor_type == LocationRequest.RequestorType.REQUESTOR_TYPE_APP
        val emergency = request.emergency || request.in_emergency_mode
        return nfw && !local && !emergency
    }

    private fun near(a: Fix, b: Fix): Boolean {
        val gap = AnalyzerSupport.saturatingSub(a.atNs, b.atNs)
        return gap in -PAIR_GAP_NS..PAIR_GAP_NS
    }

    private fun finding(
        reason: String,
        evidence: List<Long>,
        confidence: Confidence,
        event: NormalizedEvent,
        ctx: SimContext,
        tags: List<String>,
        formatArgs: List<FindingFormatArg>,
        clusterSeq: Long = evidence.first(),
    ): Finding = Finding(
        analyzerId = ID,
        analyzerVersion = VERSION,
        sim = ctx.sim,
        rawSeverity = RawSeverity.INFO,
        signalClass = SignalClass.WEAK,
        incidentType = IncidentType.LOCATION_REQUESTED,
        reason = reason,
        signalKey = "$ID.$reason",
        phenomenon = "$ID.$reason",
        tags = tags,
        clusterKey = "$ID.$clusterSeq",
        evidenceSeqs = evidence,
        gatesEvaluated = emptyList(),
        rateBased = false,
        confidence = confidence,
        cellKey = ctx.cellKey,
        tsElapsedNs = event.ts_elapsed_ns,
        tsEpochMs = event.ts_wall_ms.coerceAtLeast(0L),
        formatArgs = formatArgs,
    )

    companion object {
        const val ID: String = "positioning_disagreement"
        const val VERSION: Int = 2
        const val REASON_DISAGREEMENT: String = "position_disagreement"
        const val REASON_NFW_CONTEXT: String = "nfw_position_context"
        const val REFERENCE_GNSS: String = "gnss"
        const val REFERENCE_WIFI: String = "wifi"

        /** The smallest distance that can disagree: 2 km. */
        const val MIN_DISAGREEMENT_M: Double = 2_000.0

        /** The distance limit is this many times the sum of the two accuracy radii, at least. */
        const val ACCURACY_FACTOR: Double = 3.0

        /** A satellite or Wi-Fi fix less precise than this is skipped (tunnels and indoors). */
        const val REFERENCE_MAX_ACCURACY_M: Int = 100

        /** A network fix less precise than this cannot show a disagreement and is skipped. */
        const val NETWORK_MAX_ACCURACY_M: Int = 50_000

        /** The two fixes of one pair are at most 10 s apart. */
        const val PAIR_GAP_NS: Long = 10_000_000_000L

        /** Two disagreeing pairs in a row count when they are at most 30 s apart. */
        const val STREAK_WINDOW_NS: Long = 30_000_000_000L

        /** An open disagreement closes after 2 minutes without a disagreeing pair. */
        const val OPEN_IDLE_NS: Long = 120_000_000_000L

        /** The mean radius of the Earth in metres (IUGG). */
        const val EARTH_RADIUS_M: Double = 6_371_008.8

        private const val E7: Double = 10_000_000.0
        private const val MAX_LAT_E7: Int = 900_000_000
        private const val MAX_LON_E7: Int = 1_800_000_000

        /** True when the position is in range and not exactly 0,0 (a common "no fix" value). */
        fun validPosition(latE7: Int, lonE7: Int): Boolean =
            latE7 in -MAX_LAT_E7..MAX_LAT_E7 && lonE7 in -MAX_LON_E7..MAX_LON_E7 && !(latE7 == 0 && lonE7 == 0)

        /** The great-circle (haversine) distance in metres between two positions in degrees times 10^7. */
        fun distanceM(aLatE7: Int, aLonE7: Int, bLatE7: Int, bLonE7: Int): Double {
            val lat1 = Math.toRadians(aLatE7 / E7)
            val lat2 = Math.toRadians(bLatE7 / E7)
            val dLat = lat2 - lat1
            val dLon = Math.toRadians(bLonE7 / E7 - aLonE7 / E7)
            val h = sin(dLat / 2) * sin(dLat / 2) + cos(lat1) * cos(lat2) * sin(dLon / 2) * sin(dLon / 2)
            return 2.0 * EARTH_RADIUS_M * asin(min(1.0, sqrt(h.coerceAtLeast(0.0))))
        }
    }
}
