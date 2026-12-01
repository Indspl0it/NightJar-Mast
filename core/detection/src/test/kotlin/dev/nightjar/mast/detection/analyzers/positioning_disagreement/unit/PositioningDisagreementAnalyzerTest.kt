package dev.nightjar.mast.detection.analyzers.positioning_disagreement.unit

import com.google.common.truth.Truth.assertThat
import com.google.common.truth.Truth.assertWithMessage
import dev.nightjar.mast.core.api.finding.FindingFormatArg
import dev.nightjar.mast.core.api.model.detection.Finding
import dev.nightjar.mast.core.api.model.detection.IncidentType
import dev.nightjar.mast.core.api.model.detection.RawSeverity
import dev.nightjar.mast.core.api.model.detection.SignalClass
import dev.nightjar.mast.core.api.model.detection.SimContext
import dev.nightjar.mast.detection.analyzers.network_downgrade.fixtureDir
import dev.nightjar.mast.detection.analyzers.network_downgrade.fixtures
import dev.nightjar.mast.detection.analyzers.network_downgrade.laneFor
import dev.nightjar.mast.detection.analyzers.positioning_disagreement.PositioningDisagreementAnalyzer
import dev.nightjar.mast.detection.analyzers.positioning_disagreement.PositioningDisagreementAnalyzer.Companion.distanceM
import dev.nightjar.mast.detection.analyzers.positioning_disagreement.PositioningDisagreementState
import dev.nightjar.mast.detection.runtime.exec.simContext
import nightjar.contract.v1.Confidence
import nightjar.contract.v1.LocationRequest
import nightjar.contract.v1.NormalizedEvent
import nightjar.contract.v1.PositionObserved
import nightjar.contract.v1.PositionObserved.Provider
import nightjar.contract.v1.Source
import org.junit.Test

// Synthetic positions only: made-up points in the open sea near 0.5 N, 0.5 E. No real fix.

class PositioningDisagreementAnalyzerTest {
    private val analyzer = PositioningDisagreementAnalyzer()
    private var seq = 0L
    private var state = analyzer.initialState()

    private fun envelope(s: Long, source: Source = Source.SOURCE_FW, confidence: Confidence = Confidence.CONFIDENCE_MEDIUM): NormalizedEvent {
        seq++
        return NormalizedEvent(
            seq = seq,
            ts_elapsed_ns = s * NS,
            sim = 0,
            source = source,
            confidence = confidence,
            backend = "aosp",
            ts_wall_ms = BASE_WALL_MS + s * 1_000L,
            schema_minor = 1,
        )
    }

    private fun fix(
        s: Long,
        provider: Provider,
        latE7: Int = BASE_LAT_E7,
        lonE7: Int = BASE_LON_E7,
        accuracy: Int,
        valid: Boolean = true,
        confidence: Confidence = Confidence.CONFIDENCE_MEDIUM,
    ) = envelope(s, confidence = confidence).copy(
        position_observed = PositionObserved(provider = provider, lat_e7 = latE7, lon_e7 = lonE7, accuracy_m = accuracy, valid = valid),
    )

    private fun gnss(s: Long, accuracy: Int = 8, latE7: Int = BASE_LAT_E7) = fix(s, Provider.PROVIDER_GNSS, latE7 = latE7, accuracy = accuracy)

    private fun wifi(s: Long, accuracy: Int = 30, latE7: Int = BASE_LAT_E7) = fix(s, Provider.PROVIDER_WIFI, latE7 = latE7, accuracy = accuracy)

    /** A network fix [offsetE7] (degrees times 10^7) north of the base point. */
    private fun network(s: Long, accuracy: Int = 150, offsetE7: Int = FAR_OFFSET_E7) =
        fix(s, Provider.PROVIDER_NETWORK_LPP, latE7 = BASE_LAT_E7 + offsetE7, accuracy = accuracy)

    private fun nfw(
        s: Long,
        requestor: LocationRequest.RequestorType = LocationRequest.RequestorType.REQUESTOR_TYPE_CARRIER,
        emergency: Boolean = false,
    ) = envelope(s, source = Source.SOURCE_NFW).copy(
        location_request = LocationRequest(
            protocol = LocationRequest.Protocol.PROTOCOL_NFW_UNSPECIFIED,
            requestor_type = requestor,
            requestor_masked = "carrier",
            emergency = emergency,
            responded = true,
        ),
    )

    private fun feed(vararg events: NormalizedEvent, ctx: SimContext = simContext()): List<Finding> {
        val findings = ArrayList<Finding>()
        for (event in events) {
            val step = analyzer.onEvent(event, ctx, state, event.ts_elapsed_ns)
            state = step.state
            findings += step.findings
        }
        return findings
    }

    private fun tick(s: Long): List<Finding> {
        val step = analyzer.onTick(simContext(), state, s * NS)
        state = step.state
        return step.findings
    }

    /** Two disagreeing pairs 10 s apart: satellite 8 m, network 150 m, 4.1 km apart. */
    private fun twoFarPairs(start: Long = 0): Array<NormalizedEvent> =
        arrayOf(gnss(start), network(start + 1), gnss(start + 10), network(start + 11))

    @Test
    fun `two pairs 4 km apart ten seconds apart record a weak disagreement`() {
        val events = twoFarPairs()

        val finding = feed(*events).single()

        assertThat(finding.reason).isEqualTo("position_disagreement")
        assertThat(finding.rawSeverity).isEqualTo(RawSeverity.INFO)
        assertThat(finding.signalClass).isEqualTo(SignalClass.WEAK)
        assertThat(finding.incidentType).isEqualTo(IncidentType.LOCATION_REQUESTED)
        assertThat(finding.evidenceSeqs).containsExactlyElementsIn(events.map { it.seq }).inOrder()
        assertThat(finding.tsElapsedNs).isEqualTo(11L * NS)
        assertThat(finding.confidence).isEqualTo(Confidence.CONFIDENCE_MEDIUM)
        val distance = (finding.formatArgs.first() as FindingFormatArg.Count).value
        assertThat(distance).isIn(4_050L..4_150L)
        assertThat(finding.formatArgs.last()).isEqualTo(FindingFormatArg.Token("gnss"))
    }

    @Test
    fun `one disagreeing pair is not enough`() {
        assertThat(feed(gnss(0), network(1))).isEmpty()
    }

    @Test
    fun `a satellite fix with an accuracy of 300 m is skipped`() {
        assertThat(feed(gnss(0, accuracy = 300), network(1), gnss(10, accuracy = 300), network(11))).isEmpty()
        assertThat(PositioningDisagreementState.decode(state).skipped).isEqualTo(2)
        assertThat(PositioningDisagreementState.decode(state).gnss).isNull()
    }

    @Test
    fun `a satellite fix with an accuracy of exactly 100 m is used`() {
        assertThat(feed(gnss(0, accuracy = 100), network(1), gnss(10, accuracy = 100), network(11))).hasSize(1)
    }

    @Test
    fun `a location delivery to the carrier during the disagreement is attached to the same incident`() {
        val disagreement = feed(*twoFarPairs()).single()
        val delivery = nfw(15)

        val context = feed(delivery).single()

        assertThat(context.reason).isEqualTo("nfw_position_context")
        assertThat(context.signalClass).isEqualTo(SignalClass.WEAK)
        assertThat(context.rawSeverity).isEqualTo(RawSeverity.INFO)
        assertThat(context.incidentType).isEqualTo(disagreement.incidentType)
        assertThat(context.clusterKey).isEqualTo(disagreement.clusterKey)
        assertThat(context.evidenceSeqs).containsAtLeastElementsIn(disagreement.evidenceSeqs)
        assertThat(context.evidenceSeqs).contains(delivery.seq)
        // One context finding per disagreement.
        assertThat(feed(nfw(20))).isEmpty()
    }

    @Test
    fun `a location delivery with no open disagreement makes nothing`() {
        assertThat(feed(nfw(1))).isEmpty()
        assertThat(feed(gnss(10), network(11), nfw(12))).isEmpty()
    }

    @Test
    fun `emergency and app deliveries are not context`() {
        feed(*twoFarPairs())
        assertThat(feed(nfw(16, emergency = true))).isEmpty()
        assertThat(feed(nfw(17, requestor = LocationRequest.RequestorType.REQUESTOR_TYPE_APP))).isEmpty()
        assertThat(feed(nfw(18))).hasSize(1)
    }

    @Test
    fun `the output alone is information only`() {
        val descriptor = analyzer.descriptor
        for (reason in listOf("position_disagreement", "nfw_position_context")) {
            assertWithMessage(reason).that(descriptor.signalClassFor(reason, RawSeverity.INFO)).isEqualTo(SignalClass.WEAK)
            assertWithMessage(reason).that(descriptor.signals.single { it.key == reason }.raw).isEqualTo(RawSeverity.INFO)
        }
        assertThat(descriptor.severityOut).contains(RawSeverity.INFO)
    }

    @Test
    fun `positions that agree make nothing and reset the run`() {
        assertThat(feed(gnss(0), network(1, offsetE7 = NEAR_OFFSET_E7), gnss(10), network(11, offsetE7 = NEAR_OFFSET_E7))).isEmpty()
        assertThat(feed(gnss(20), network(21), gnss(30), network(31, offsetE7 = NEAR_OFFSET_E7), gnss(40), network(41))).isEmpty()
    }

    @Test
    fun `the distance limit grows with the accuracy`() {
        // 4.1 km is inside 3 x (8 m + 1500 m) = 4.5 km, so the pairs agree.
        assertThat(feed(gnss(0), network(1, accuracy = 1_500), gnss(10), network(11, accuracy = 1_500))).isEmpty()
    }

    @Test
    fun `disagreeing pairs more than 30 seconds apart make nothing`() {
        assertThat(feed(gnss(0), network(1), gnss(40), network(41))).isEmpty()
    }

    @Test
    fun `one network fix is used in one pair only`() {
        assertThat(feed(gnss(0), network(1), gnss(2), gnss(3), gnss(5))).isEmpty()
    }

    @Test
    fun `fixes more than ten seconds apart are not paired`() {
        assertThat(feed(gnss(0), network(11), gnss(30), network(41))).isEmpty()
    }

    @Test
    fun `a network fix that comes before the satellite fix is paired when the satellite fix arrives`() {
        assertThat(feed(network(0), gnss(1), network(10), gnss(11))).hasSize(1)
    }

    @Test
    fun `a Wi-Fi fix is the reference when no satellite fix is near`() {
        val finding = feed(wifi(0), network(1), wifi(10), network(11)).single()
        assertThat(finding.formatArgs.last()).isEqualTo(FindingFormatArg.Token("wifi"))
        assertThat(finding.tags).containsExactly("positioning_disagreement.reference.wifi")
    }

    @Test
    fun `the satellite fix is preferred over a Wi-Fi fix`() {
        // Wi-Fi agrees with the network, the satellites do not: the satellite pair decides.
        val farWifi = BASE_LAT_E7 + FAR_OFFSET_E7
        assertThat(feed(wifi(0, latE7 = farWifi), gnss(0), network(1), wifi(10, latE7 = farWifi), gnss(10), network(11))).hasSize(1)
    }

    @Test
    fun `an open disagreement makes no second finding until it closes`() {
        assertThat(feed(*twoFarPairs())).hasSize(1)
        assertThat(feed(gnss(20), network(21), gnss(30), network(31))).isEmpty()
        // An agreeing pair closes it; two new disagreeing pairs open a new one.
        assertThat(feed(gnss(40), network(41, offsetE7 = NEAR_OFFSET_E7))).isEmpty()
        assertThat(feed(*twoFarPairs(start = 50))).hasSize(1)
    }

    @Test
    fun `an open disagreement closes after two minutes without a disagreeing pair`() {
        feed(*twoFarPairs())
        assertThat(tick(100)).isEmpty()
        assertThat(PositioningDisagreementState.decode(state).isOpen).isTrue()
        assertThat(tick(132)).isEmpty()
        assertThat(PositioningDisagreementState.decode(state).isOpen).isFalse()
        assertThat(feed(nfw(133))).isEmpty()
    }

    @Test
    fun `the next deadline is the earliest window end and the tick works from then on`() {
        assertThat(analyzer.nextDeadlineNs(analyzer.initialState(), 0L)).isNull()
        assertThat(analyzer.nextDeadlineNs(byteArrayOf(1, 2, 3), 0L)).isNull()

        feed(*twoFarPairs())
        val open = state
        // The last far pair is at 11 s. The streak window of 30 s ends before the open window of 120 s.
        val deadline = analyzer.nextDeadlineNs(open, 0L)
        assertThat(deadline).isEqualTo(11L * NS + PositioningDisagreementAnalyzer.STREAK_WINDOW_NS + 1)
        assertThat(analyzer.onTick(simContext(), open, deadline!! - 1).state).isEqualTo(open)
        assertThat(analyzer.onTick(simContext(), open, deadline).state).isNotEqualTo(open)

        val afterStreak = analyzer.onTick(simContext(), open, deadline).state
        assertThat(analyzer.nextDeadlineNs(afterStreak, 0L))
            .isEqualTo(11L * NS + PositioningDisagreementAnalyzer.OPEN_IDLE_NS + 1)
    }

    @Test
    fun `a tick with nothing to close keeps the state bytes`() {
        val before = state
        assertThat(analyzer.onTick(simContext(), before, 5L * NS).state).isSameInstanceAs(before)
    }

    @Test
    fun `the descriptor is quiet during an emergency call and the analyzer keeps its own state`() {
        for (reason in listOf(PositioningDisagreementAnalyzer.REASON_DISAGREEMENT, PositioningDisagreementAnalyzer.REASON_NFW_CONTEXT)) {
            assertWithMessage(reason).that(analyzer.descriptor.quietDuringEmergencyCallFor(reason)).isTrue()
        }
        // The runner drops the findings in a call. The analyzer itself still follows the events.
        assertThat(feed(*twoFarPairs()).single().reason).isEqualTo(PositioningDisagreementAnalyzer.REASON_DISAGREEMENT)
    }

    @Test
    fun `fixes that are not usable are skipped and counted`() {
        val skipped = listOf(
            fix(0, Provider.PROVIDER_GNSS, accuracy = 8, valid = false),
            fix(1, Provider.PROVIDER_GNSS, latE7 = 0, lonE7 = 0, accuracy = 8),
            fix(2, Provider.PROVIDER_GNSS, latE7 = 900_000_001, accuracy = 8),
            fix(3, Provider.PROVIDER_GNSS, lonE7 = -1_800_000_001, accuracy = 8),
            fix(4, Provider.PROVIDER_GNSS, accuracy = 0),
            fix(5, Provider.PROVIDER_GNSS, accuracy = -1),
            fix(6, Provider.PROVIDER_FUSED, accuracy = 8),
            fix(7, Provider.PROVIDER_UNSPECIFIED, accuracy = 8),
            fix(8, Provider.PROVIDER_GNSS, accuracy = 8, confidence = Confidence.CONFIDENCE_LOW),
            fix(9, Provider.PROVIDER_NETWORK_LPP, accuracy = 50_001),
            fix(10, Provider.PROVIDER_WIFI, accuracy = 101),
        )
        assertThat(feed(*skipped.toTypedArray())).isEmpty()
        val decoded = PositioningDisagreementState.decode(state)
        assertThat(decoded.skipped).isEqualTo(skipped.size.toLong())
        assertThat(decoded.gnss).isNull()
        assertThat(decoded.wifi).isNull()
        assertThat(decoded.network).isNull()
    }

    @Test
    fun `a time jump backwards forgets the fixes`() {
        feed(gnss(100), network(101))
        // The clock goes back: the first pair is forgotten, so one more pair is not enough.
        assertThat(feed(gnss(50), network(51))).isEmpty()
        assertThat(feed(gnss(60), network(61))).hasSize(1)
    }

    @Test
    fun `other events leave the state unchanged`() {
        val before = state
        val other = envelope(1).copy(location_request = null)
        assertThat(analyzer.onEvent(other, simContext(), before, NS).state).isSameInstanceAs(before)
    }

    @Test
    fun `the state survives a round trip and bad bytes give the empty state`() {
        feed(*twoFarPairs())
        val decoded = PositioningDisagreementState.decode(state)
        assertThat(PositioningDisagreementState.decode(decoded.encode())).isEqualTo(decoded)
        assertThat(PositioningDisagreementState.decode(ByteArray(0))).isEqualTo(PositioningDisagreementState())
        assertThat(PositioningDisagreementState.decode(byteArrayOf(9, 9, 9))).isEqualTo(PositioningDisagreementState())
        assertThat(PositioningDisagreementState.decode(state + byteArrayOf(0))).isEqualTo(PositioningDisagreementState())
    }

    @Test
    fun `the great-circle distance is right on the equator, near the poles and across 180 degrees`() {
        // One degree of longitude on the equator: 2 pi R / 360.
        assertThat(distanceM(0, 0, 0, 10_000_000)).isWithin(1.0).of(111_195.08)
        assertThat(distanceM(0, 1_799_500_000, 0, -1_799_500_000)).isWithin(1.0).of(11_119.5)
        assertThat(distanceM(899_000_000, 0, 899_000_000, 1_800_000_000)).isWithin(1.0).of(22_239.0)
        assertThat(distanceM(BASE_LAT_E7, BASE_LON_E7, BASE_LAT_E7, BASE_LON_E7)).isEqualTo(0.0)
        assertThat(distanceM(BASE_LAT_E7, BASE_LON_E7, BASE_LAT_E7 + FAR_OFFSET_E7, BASE_LON_E7)).isWithin(5.0).of(4_100.0)
    }

    @Test
    fun `every fixture gives the expected findings`() {
        val all = fixtures(fixtureDir(PositioningDisagreementAnalyzer.ID))
        assertThat(all.map { it.name }).containsAtLeast(
            "gnss_disagreement_then_nfw_request",
            "wifi_disagreement",
            "normal_day_agree",
            "travel_fast_train_consistent",
            "dense_city_noisy_network_fix",
            "one_far_pair_then_agreement",
            "indoor_poor_gnss",
            "fused_and_low_confidence_fixes",
            "emergency_session_disagreement",
            "unusable_fixes",
        )
        for (fixture in all) {
            val lane = laneFor(PositioningDisagreementAnalyzer(), fixture)
            val found = lane.feedAll(fixture.events.events)
            assertWithMessage(fixture.name)
                .that(found.map { Triple(it.reason, it.rawSeverity, it.evidenceSeqs) })
                .isEqualTo(fixture.expected.map { Triple(it.reason, it.severity, it.evidenceSeqs) })
            for (expected in fixture.expected) {
                assertThat(expected.analyzer).isEqualTo(PositioningDisagreementAnalyzer.ID)
                assertThat(expected.version).isEqualTo(PositioningDisagreementAnalyzer.VERSION)
            }
        }
    }

    private companion object {
        const val NS = 1_000_000_000L
        const val BASE_WALL_MS = 1_700_000_000_000L
        const val BASE_LAT_E7 = 5_000_000
        const val BASE_LON_E7 = 5_000_000

        /** 4.1 km north: 4100 / (pi R / 180) degrees. */
        const val FAR_OFFSET_E7 = 368_727

        /** 300 m north. */
        const val NEAR_OFFSET_E7 = 26_980
    }
}
