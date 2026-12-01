package dev.nightjar.mast.detection.analyzers.imsi_exposure_ratio

import com.google.common.truth.Truth.assertThat
import com.google.common.truth.Truth.assertWithMessage
import dev.nightjar.mast.core.api.analyzer.descriptor.AnalyzerDescriptorYaml
import dev.nightjar.mast.core.api.fakes.service.FakeBaselineQuery
import dev.nightjar.mast.core.api.model.detection.Finding
import dev.nightjar.mast.core.api.model.detection.IncidentType
import dev.nightjar.mast.core.api.model.detection.RawSeverity
import dev.nightjar.mast.core.api.model.detection.SignalClass
import dev.nightjar.mast.core.api.model.detection.SimContext
import dev.nightjar.mast.core.api.model.entity.BaselineSnapshot
import dev.nightjar.mast.core.api.service.detection.BaselineKey
import dev.nightjar.mast.core.api.service.detection.BaselineQuery
import dev.nightjar.mast.dal.api.model.Plmn
import dev.nightjar.mast.dal.api.plugin.SimSlot
import dev.nightjar.mast.detection.analyzers.support.AnalyzerFixtures
import dev.nightjar.mast.detection.analyzers.support.BundledAnalyzers
import dev.nightjar.mast.detection.analyzers.support.REPLAY_SIM
import dev.nightjar.mast.detection.analyzers.support.checkUnavailableStates
import dev.nightjar.mast.detection.analyzers.support.replayFixture
import dev.nightjar.mast.detection.analyzers.support.replaySimContext
import nightjar.contract.v1.Confidence
import nightjar.contract.v1.EncryptedLogMeta
import nightjar.contract.v1.IdentityRequested
import nightjar.contract.v1.IdentityType
import nightjar.contract.v1.MonitoringGap
import nightjar.contract.v1.NormalizedEvent
import nightjar.contract.v1.RejectReceived
import nightjar.contract.v1.RrcEventObserved
import nightjar.contract.v1.SimChanged
import org.junit.Test
import java.util.Optional

class ImsiExposureRatioAnalyzerTest {
    private val baselines = FakeBaselineQuery().apply {
        put(snapshot(0.025))
        setLearning(REPLAY_SIM, false)
    }
    private val setupLength = Optional.of(UplinkSetupLength { SETUP_LENGTH })
    private val setupCode = Optional.of(UplinkSetupLogCode { SETUP_LOG_CODE })
    private val analyzer = ImsiExposureRatioAnalyzer(Optional.of(baselines), setupLength, setupCode)
    private val ctx = replaySimContext()
    private var seq = 0L

    private fun snapshot(
        median: Double,
        bin: Int = BaselineSnapshot.GLOBAL_BIN,
        plmn: String = "001-01",
    ) = BaselineSnapshot(
        sim = REPLAY_SIM,
        plmn = plmn,
        metric = ImsiExposureRatioAnalyzer.METRIC,
        bin = bin,
        stats = mapOf(ImsiExposureRatioAnalyzer.MEDIAN_STAT to median, "n" to 400.0),
        learningState = "ready",
        learningDays = 28,
        updatedMs = 1_795_200_000_000L,
    )

    private fun base(atS: Long, sim: Int = 0, confidence: Confidence = Confidence.CONFIDENCE_MEDIUM) = NormalizedEvent(
        seq = ++seq,
        ts_elapsed_ns = atS * SECOND,
        sim = sim,
        confidence = confidence,
        backend = "test",
        ts_wall_ms = 1_795_200_000_000L + atS * 1000,
    )

    private fun setup(atS: Long, sim: Int = 0) =
        base(atS, sim).copy(rrc_event_observed = RrcEventObserved(kind = RrcEventObserved.Kind.KIND_CONNECTION_SETUP))

    private fun request(
        atS: Long,
        type: IdentityType = IdentityType.IDENTITY_TYPE_IMSI,
        sim: Int = 0,
        confidence: Confidence = Confidence.CONFIDENCE_MEDIUM,
    ) =
        base(atS, sim, confidence).copy(identity_requested = IdentityRequested(identity_type = type))

    private fun reject(
        atS: Long,
        cause: Int,
        procedure: RejectReceived.Procedure = RejectReceived.Procedure.PROCEDURE_TAU,
        reattach: Boolean? = null,
    ) =
        base(atS)
            .copy(reject_received = RejectReceived(procedure = procedure, cause = cause, reattach_required = reattach))

    private fun meta(
        atS: Long,
        length: Int = SETUP_LENGTH,
        code: Int = SETUP_LOG_CODE,
        direction: EncryptedLogMeta.Direction = EncryptedLogMeta.Direction.DIRECTION_UL,
        count: Int = 0,
    ) =
        base(atS).copy(
            encrypted_log_meta = EncryptedLogMeta(log_code = code, length = length, direction = direction, count = count),
        )

    /** [n] setups [everyS] apart from [startS], with an IMSI request after each setup number in [exposed]. */
    private fun burst(
        n: Int,
        exposed: Set<Int>,
        startS: Long = START_S,
        everyS: Long = 50L,
    ): List<NormalizedEvent> = (1..n).flatMap { i ->
        val at = startS + (i - 1) * everyS
        if (i in exposed) listOf(setup(at), request(at + 2)) else listOf(setup(at))
    }

    private class Run(val findings: List<Finding>, val state: ByteArray)

    private fun run(
        events: List<NormalizedEvent>,
        endS: Long? = END_S,
        context: SimContext = ctx,
        target: ImsiExposureRatioAnalyzer = analyzer,
        start: ByteArray = target.initialState(),
    ): Run {
        var state = start
        val findings = ArrayList<Finding>()
        for (event in events) {
            val step = target.onEvent(event, context, state, event.ts_elapsed_ns)
            state = step.state
            findings += step.findings
        }
        if (endS != null) {
            val step = target.onTick(context, state, endS * SECOND)
            state = step.state
            findings += step.findings
        }
        return Run(findings, state)
    }

    @Test
    fun `a 9 percent day with 6 exposures against a 2_5 percent baseline gives a medium rate finding`() {
        val events = burst(66, setOf(11, 22, 33, 44, 55, 66))
        val found = run(events).findings
        assertThat(found).hasSize(1)
        val finding = found.single()
        assertThat(finding.reason).isEqualTo(ImsiExposureRatioAnalyzer.REASON)
        assertThat(finding.signalClass).isEqualTo(SignalClass.MEDIUM)
        assertThat(finding.rawSeverity).isEqualTo(RawSeverity.LOW)
        assertThat(finding.incidentType).isEqualTo(IncidentType.SIM_ID_REQUESTED)
        assertThat(finding.rateBased).isTrue()
        assertThat(finding.sim).isEqualTo(REPLAY_SIM)
        assertThat(finding.confidence).isEqualTo(Confidence.CONFIDENCE_MEDIUM)
        assertThat(finding.evidenceSeqs).hasSize(6)
        assertThat(finding.tags).contains(ImsiExposureRatioAnalyzer.RATIO_TAG + 91)
        assertThat(finding.tags).contains(ImsiExposureRatioAnalyzer.BASELINE_TAG + 25)
        assertThat(finding.tags.any { it.startsWith(ImsiExposureRatioAnalyzer.Z_TAG) }).isTrue()
        assertThat(finding.tsEpochMs).isGreaterThan(0L)
        // The descriptor gives the same class, so the runtime keeps MEDIUM.
        val asset = BundledAnalyzers.descriptor(STEM)
        assertThat(asset.signalClassFor(finding.reason, finding.rawSeverity)).isEqualTo(SignalClass.MEDIUM)
    }

    @Test
    fun `during the learning period the finding is still made and is rate-based so correlation caps it at info`() {
        baselines.setLearning(REPLAY_SIM, true)
        val found = run(burst(66, setOf(11, 22, 33, 44, 55, 66))).findings
        assertThat(found).hasSize(1)
        assertThat(found.single().rateBased).isTrue()
        val asset = BundledAnalyzers.descriptor(STEM)
        assertThat(asset.signals.single().baselineRate).isTrue()
    }

    @Test
    fun `two exposures never give a finding, even at a high ratio`() {
        assertThat(run(burst(10, setOf(5, 10))).findings).isEmpty()
        assertThat(run(burst(22, setOf(11, 22))).findings).isEmpty()
    }

    @Test
    fun `the usual rate and a tail at or above 0_05 give no finding`() {
        // 3 in 120 is the baseline rate.
        assertThat(run(burst(120, setOf(20, 40, 60), everyS = 25L)).findings).isEmpty()
        // 3 in 35: the tail is about 0.056.
        assertThat(run(burst(35, setOf(10, 20, 30))).findings).isEmpty()
        // 3 in 33: the tail is about 0.048.
        assertThat(run(burst(33, setOf(10, 20, 30))).findings).hasSize(1)
    }

    @Test
    fun `the test runs only when an hour is complete`() {
        val events = burst(66, setOf(11, 22, 33, 44, 55, 66))
        assertThat(run(events, endS = null).findings).isEmpty()
        assertThat(run(events, endS = 11 * HOUR_S - 1).findings).isEmpty()
        assertThat(run(events, endS = 11 * HOUR_S).findings).hasSize(1)
    }

    @Test
    fun `no baseline, an empty optional or a failing query gives no finding`() {
        val events = burst(66, setOf(11, 22, 33, 44, 55, 66))
        assertThat(run(events, target = ImsiExposureRatioAnalyzer(Optional.of(FakeBaselineQuery()))).findings).isEmpty()
        assertThat(run(events, target = ImsiExposureRatioAnalyzer(Optional.empty())).findings).isEmpty()
        val failing = object : BaselineQuery {
            override fun snapshot(key: BaselineKey): BaselineSnapshot = throw IllegalStateException("store closed")
            override fun learning(sim: SimSlot): Boolean = false
        }
        assertThat(run(events, target = ImsiExposureRatioAnalyzer(Optional.of(failing))).findings).isEmpty()
        val broken = FakeBaselineQuery().apply { put(snapshot(Double.NaN)) }
        assertThat(run(events, target = ImsiExposureRatioAnalyzer(Optional.of(broken))).findings).isEmpty()
    }

    @Test
    fun `without an all-hours baseline the mean of the hourly medians is used`() {
        val hourly = FakeBaselineQuery().apply {
            put(snapshot(0.02, bin = 10))
            put(snapshot(0.03, bin = 11))
        }
        val found = run(
            burst(66, setOf(11, 22, 33, 44, 55, 66)),
            target = ImsiExposureRatioAnalyzer(Optional.of(hourly)),
        ).findings
        assertThat(found.single().tags).contains(ImsiExposureRatioAnalyzer.BASELINE_TAG + 25)
    }

    @Test
    fun `a baseline of zero counts as one percent, so sparse bins do not alarm on three exposures`() {
        val zero = FakeBaselineQuery().apply { put(snapshot(0.0)) }
        val target = ImsiExposureRatioAnalyzer(Optional.of(zero))
        // 3 in 66 at 1 percent: the tail is about 0.03, a finding.
        assertThat(run(burst(66, setOf(20, 40, 60)), target = target).findings).hasSize(1)
        // 3 in 200 at 1 percent: the tail is about 0.32, no finding.
        assertThat(run(burst(200, setOf(50, 100, 150), everyS = 15L), target = target).findings).isEmpty()
    }

    @Test
    fun `only one exposure counts in each connection and identity types without a permanent identity do not count`() {
        val events = (1..66).flatMap { i ->
            val at = START_S + (i - 1) * 50L
            when {
                i % 11 == 0 -> listOf(setup(at), request(at + 1), request(at + 2, IdentityType.IDENTITY_TYPE_IMEI))
                i % 7 == 0 -> listOf(setup(at), request(at + 1, IdentityType.IDENTITY_TYPE_GUTI))
                else -> listOf(setup(at))
            }
        }
        val found = run(events).findings.single()
        assertThat(found.evidenceSeqs).hasSize(6)
        // Without the setups between them, six requests count as one exposure.
        val noSetups = (1..6).map { request(START_S + it * 10L) } + burst(60, emptySet(), START_S + 100)
        assertThat(run(noSetups).findings).isEmpty()
    }

    @Test
    fun `forcing reject causes and a detach without re-attach are exposures, other causes are not`() {
        val forcing = (1..66).flatMap { i ->
            val at = START_S + (i - 1) * 50L
            if (i % 11 == 0) {
                listOf(setup(at), reject(at + 1, cause = listOf(3, 6, 9, 11, 15, 35)[i / 11 - 1]))
            } else {
                listOf(setup(at))
            }
        }
        assertThat(run(forcing).findings).hasSize(1)
        val detach = (1..66).flatMap { i ->
            val at = START_S + (i - 1) * 50L
            if (i % 11 == 0) {
                listOf(
                    setup(at),
                    reject(
                        at + 1,
                        cause = 0,
                        procedure = RejectReceived.Procedure.PROCEDURE_DETACH_NW,
                        reattach = false,
                    ),
                )
            } else {
                listOf(setup(at))
            }
        }
        assertThat(run(detach).findings).hasSize(1)
        val harmless = (1..66).flatMap { i ->
            val at = START_S + (i - 1) * 50L
            if (i % 11 == 0) listOf(setup(at), reject(at + 1, cause = 21)) else listOf(setup(at))
        }
        assertThat(run(harmless).findings).isEmpty()
    }

    @Test
    fun `log header setups count connections without double counting the radio-resource lines`() {
        // The headers alone count the connections.
        val metaOnly = (1..66).flatMap { i ->
            val at = START_S + (i - 1) * 50L
            if (i % 11 == 0) listOf(meta(at), request(at + 2)) else listOf(meta(at))
        }
        assertThat(run(metaOnly).findings).hasSize(1)
        // Both sources for the same connections: still 66 connections, not 132.
        val both = (1..66).flatMap { i ->
            val at = START_S + (i - 1) * 50L
            val pair = listOf(setup(at), meta(at + 1))
            if (i % 11 == 0) pair + request(at + 2) else pair
        }
        assertThat(run(both).findings.single().tags).contains(ImsiExposureRatioAnalyzer.RATIO_TAG + 91)
        // Other sizes, other codes and downlink records are not setups.
        val notSetups = (1..66).flatMap { i ->
            val at = START_S + (i - 1) * 50L
            val record = when (i % 3) {
                0 -> meta(at, length = 40)
                1 -> meta(at, code = 0xB0C0)
                else -> meta(at, direction = EncryptedLogMeta.Direction.DIRECTION_DL)
            }
            if (i % 11 == 0) listOf(record, request(at + 2)) else listOf(record)
        }
        assertThat(run(notSetups).findings).isEmpty()
    }

    @Test
    fun `without a setup length from the profile no log header counts`() {
        val metaOnly = (1..66).flatMap { i ->
            val at = START_S + (i - 1) * 50L
            if (i % 11 == 0) listOf(meta(at), request(at + 2)) else listOf(meta(at))
        }
        val noBinding = ImsiExposureRatioAnalyzer(Optional.of(baselines))
        val unknownLength = ImsiExposureRatioAnalyzer(Optional.of(baselines), Optional.of(UplinkSetupLength { null }), setupCode)
        val zeroLength = ImsiExposureRatioAnalyzer(Optional.of(baselines), Optional.of(UplinkSetupLength { 0 }), setupCode)

        assertThat(run(metaOnly).findings).hasSize(1)
        assertThat(run(metaOnly, target = noBinding).findings).isEmpty()
        assertThat(run(metaOnly, target = unknownLength).findings).isEmpty()
        assertThat(run(metaOnly, target = zeroLength).findings).isEmpty()
    }

    @Test
    fun `the length comes from the profile, so another length counts and the old one does not`() {
        val other = SETUP_LENGTH + 8
        val target = ImsiExposureRatioAnalyzer(Optional.of(baselines), Optional.of(UplinkSetupLength { other }), setupCode)
        val headers = { length: Int ->
            (1..66).flatMap { i ->
                val at = START_S + (i - 1) * 50L
                if (i % 11 == 0) listOf(meta(at, length = length), request(at + 2)) else listOf(meta(at, length = length))
            }
        }

        assertThat(run(headers(other), target = target).findings).hasSize(1)
        assertThat(run(headers(SETUP_LENGTH), target = target).findings).isEmpty()
    }

    @Test
    fun `without a log code from the chipset data no log header counts`() {
        val metaOnly = (1..66).flatMap { i ->
            val at = START_S + (i - 1) * 50L
            if (i % 11 == 0) listOf(meta(at), request(at + 2)) else listOf(meta(at))
        }
        val noCode = ImsiExposureRatioAnalyzer(Optional.of(baselines), setupLength)
        val unknownCode = ImsiExposureRatioAnalyzer(Optional.of(baselines), setupLength, Optional.of(UplinkSetupLogCode { null }))
        val outOfRange = ImsiExposureRatioAnalyzer(
            Optional.of(baselines),
            setupLength,
            Optional.of(UplinkSetupLogCode { UplinkSetupLogCode.MAX_LOG_CODE + 1 }),
        )

        assertThat(run(metaOnly).findings).hasSize(1)
        assertThat(run(metaOnly, target = noCode).findings).isEmpty()
        assertThat(run(metaOnly, target = unknownCode).findings).isEmpty()
        assertThat(run(metaOnly, target = outOfRange).findings).isEmpty()
    }

    @Test
    fun `the log code comes from the chipset data, so another code counts and the old one does not`() {
        val other = 0xB0C0
        val target = ImsiExposureRatioAnalyzer(Optional.of(baselines), setupLength, Optional.of(UplinkSetupLogCode { other }))
        val headers = { code: Int ->
            (1..66).flatMap { i ->
                val at = START_S + (i - 1) * 50L
                if (i % 11 == 0) listOf(meta(at, code = code), request(at + 2)) else listOf(meta(at, code = code))
            }
        }

        assertThat(run(headers(other), target = target).findings).hasSize(1)
        assertThat(run(headers(SETUP_LOG_CODE), target = target).findings).isEmpty()
    }

    @Test
    fun `a counted header event stands for that many connections`() {
        // 22 events of 3 setups each are the 66 connections of the test above.
        val exposedAfter = setOf(4, 8, 11, 15, 19, 22)
        val counted = (1..22).flatMap { i ->
            val at = START_S + (i - 1) * 150L
            if (i in exposedAfter) listOf(meta(at, count = 3), request(at + 2)) else listOf(meta(at, count = 3))
        }
        assertThat(run(counted).findings).hasSize(1)
    }

    @Test
    fun `events of another SIM, of no SIM or below medium confidence are not counted`() {
        val otherSim = (1..66).flatMap { i ->
            val at = START_S + (i - 1) * 50L
            if (i % 11 == 0) listOf(setup(at), request(at + 2, sim = 1)) else listOf(setup(at))
        }
        assertThat(run(otherSim).findings).isEmpty()
        val noSim = (1..66).flatMap { i ->
            val at = START_S + (i - 1) * 50L
            if (i % 11 == 0) listOf(setup(at, sim = -1), request(at + 2)) else listOf(setup(at, sim = -1))
        }
        assertThat(run(noSim).findings).isEmpty()
        val low = (1..66).flatMap { i ->
            val at = START_S + (i - 1) * 50L
            if (i % 11 == 0) {
                listOf(setup(at), request(at + 2, confidence = Confidence.CONFIDENCE_LOW))
            } else {
                listOf(setup(at))
            }
        }
        assertThat(run(low).findings).isEmpty()
    }

    @Test
    fun `a monitoring gap inside the window gives no finding until the window is past it`() {
        val gap = base(START_S + 10, sim = -1, confidence = Confidence.CONFIDENCE_HIGH).copy(
            monitoring_gap = MonitoringGap(
                start_elapsed_ns = START_S * SECOND,
                end_elapsed_ns = (START_S + 5) * SECOND,
                reason = MonitoringGap.Reason.REASON_BRIDGE_DOWN,
            ),
        )
        val events = listOf(gap) + burst(66, setOf(11, 22, 33, 44, 55, 66), START_S + 20)
        assertThat(run(events).findings).isEmpty()
        // A gap with no end counts as ending at its event time.
        val open = gap.copy(monitoring_gap = MonitoringGap(start_elapsed_ns = START_S * SECOND, end_elapsed_ns = 0))
        assertThat(run(listOf(open) + burst(66, setOf(11, 22, 33, 44, 55, 66), START_S + 20)).findings).isEmpty()
    }

    @Test
    fun `no operator, a new operator, a SIM change or a clock that goes back start the counts again`() {
        assertThat(run(burst(66, setOf(11, 22, 33, 44, 55, 66)), context = ctx.copy(servingPlmn = null)).findings)
            .isEmpty()

        // All six exposures come in the first 36 events (30 setups), none after.
        val events = burst(66, setOf(5, 10, 15, 20, 25, 30))
        val half = 36
        assertThat(run(events).findings).hasSize(1)
        val firstHalf = run(events.take(half), endS = null)
        val other = ctx.copy(servingPlmn = Plmn("001", "02"))
        assertThat(run(events.drop(half), context = other, start = firstHalf.state).findings).isEmpty()
        assertThat(run(events.drop(half), start = firstHalf.state).findings).hasSize(1)

        // Between setup 30 (at +1450 s) and setup 31 (at +1500 s).
        val simChange = base(START_S + 1_460, sim = 0)
            .copy(sim_changed = SimChanged(change = SimChanged.Change.CHANGE_ICCID_CHANGED))
        val withChange = events.take(half) + simChange + events.drop(half)
        assertThat(run(withChange).findings).isEmpty()
        val unknownChange = simChange.copy(sim_changed = SimChanged(change = SimChanged.Change.CHANGE_UNSPECIFIED))
        assertThat(run(events.take(half) + unknownChange + events.drop(half)).findings).hasSize(1)

        val afterBoot = run(events, endS = null)
        val early = burst(3, setOf(1, 2, 3), startS = 100)
        assertThat(
            ImsiExposureRatioState.decode(run(early, endS = null, start = afterBoot.state).state)
                .hours.sumOf { it.exposures },
        )
            .isEqualTo(3)
    }

    @Test
    fun `after a finding the analyzer waits 24 hours before the next one`() {
        val first = run(burst(66, setOf(11, 22, 33, 44, 55, 66)))
        assertThat(first.findings).hasSize(1)
        val later = burst(66, setOf(11, 22, 33, 44, 55, 66), startS = START_S + 2 * HOUR_S)
        assertThat(run(later, endS = 13 * HOUR_S, start = first.state).findings).isEmpty()
        val nextDay = burst(66, setOf(11, 22, 33, 44, 55, 66), startS = START_S + 24 * HOUR_S)
        assertThat(run(nextDay, endS = 35 * HOUR_S, start = first.state).findings).hasSize(1)
    }

    @Test
    fun `the deadline is the start of the next hour after the last evaluation`() {
        assertThat(analyzer.nextDeadlineNs(analyzer.initialState(), 0L)).isNull()
        assertThat(analyzer.nextDeadlineNs(byteArrayOf(1, 2, 3), 0L)).isNull()

        val state = run(burst(30, setOf(10, 20)), endS = null).state
        assertThat(ImsiExposureRatioState.decode(state).lastEvalHour).isEqualTo(10L)
        val deadline = analyzer.nextDeadlineNs(state, START_S * SECOND)
        assertThat(deadline).isEqualTo(11 * HOUR_S * SECOND)

        // One nanosecond before the deadline the tick does nothing; at the deadline it evaluates the new hour.
        assertThat(analyzer.onTick(ctx, state, deadline!! - 1L).state).isEqualTo(state)
        val due = analyzer.onTick(ctx, state, deadline).state
        assertThat(ImsiExposureRatioState.decode(due).lastEvalHour).isEqualTo(11L)
        assertThat(analyzer.nextDeadlineNs(due, deadline)).isEqualTo(12 * HOUR_S * SECOND)
    }

    @Test
    fun `old hours leave the window`() {
        val first = run(burst(40, setOf(10, 20, 30)), endS = 11 * HOUR_S)
        // 3 in 40 has a tail of about 0.08: no finding.
        assertThat(first.findings).isEmpty()
        val state = run(emptyList(), endS = 40 * HOUR_S, start = first.state).state
        assertThat(ImsiExposureRatioState.decode(state).hours).isEmpty()
    }

    @Test
    fun `the state round-trips and a broken state starts over without throwing`() {
        val mid = run(burst(30, setOf(10, 20)), endS = null).state
        val decoded = ImsiExposureRatioState.decode(mid)
        assertThat(decoded.encode()).isEqualTo(mid)
        assertThat(decoded.hours.single().exposureSeqs).hasSize(2)
        assertThat(decoded.plmn).isEqualTo("001-01")
        for (bytes in listOf(ByteArray(0), byteArrayOf(9), byteArrayOf(1, 0), mid.copyOf(mid.size - 1), mid + 0)) {
            assertThat(ImsiExposureRatioState.decode(bytes)).isEqualTo(ImsiExposureRatioState())
            analyzer.onEvent(setup(START_S), ctx, bytes, START_S * SECOND)
            analyzer.onTick(ctx, bytes, START_S * SECOND)
        }
        assertThat(analyzer.onEvent(setup(-1), ctx, mid, 0).state).isEqualTo(mid)
    }

    @Test
    fun `the binomial tail matches known values and rejects invalid input`() {
        val tail = BinomialTail.upperTail(6, 66, 0.025)!!
        assertThat(tail).isWithin(0.002).of(0.0068)
        assertThat(BinomialTail.upperTail(3, 33, 0.025)!!).isLessThan(0.05)
        assertThat(BinomialTail.upperTail(3, 35, 0.025)!!).isGreaterThan(0.05)
        assertThat(BinomialTail.upperTail(3, 120, 0.025)).isEqualTo(1.0)
        assertThat(BinomialTail.upperTail(0, 10, 0.5)).isEqualTo(1.0)
        assertThat(BinomialTail.upperTail(3, 10, 0.0)).isEqualTo(0.0)
        assertThat(BinomialTail.upperTail(3, 10, 1.0)).isEqualTo(1.0)
        assertThat(BinomialTail.upperTail(11, 10, 0.5)).isNull()
        assertThat(BinomialTail.upperTail(-1, 10, 0.5)).isNull()
        assertThat(BinomialTail.upperTail(3, 10, Double.NaN)).isNull()
        assertThat(BinomialTail.upperTail(3, 10, 1.5)).isNull()
        // A very unusual count underflows to 0 and never throws.
        assertThat(BinomialTail.upperTail(90_000, 100_000, 0.01)).isEqualTo(0.0)
        assertThat(BinomialTail.upperTail(10, 10, 0.5)!!).isWithin(1e-12).of(1.0 / 1024)
        assertThat(BinomialTail.zScore(6, 66, 0.025)!!).isWithin(0.01).of((6 - 1.65) / Math.sqrt(66 * 0.025 * 0.975))
        assertThat(BinomialTail.zScore(1, 0, 0.5)).isNull()
        assertThat(BinomialTail.zScore(1, 10, 0.0)).isNull()
    }

    @Test
    fun `the code descriptor matches the asset descriptor`() {
        val asset = BundledAnalyzers.descriptor(STEM)
        val own = AnalyzerDescriptorYaml.decode(ImsiExposureRatioDescriptor.YAML)
        assertThat(own).isEqualTo(asset)
        assertThat(analyzer.descriptor.id).isEqualTo(ImsiExposureRatioAnalyzer.ID)
        assertThat(analyzer.meta.requires).isEqualTo(asset.requires.all.toSet())
        assertThat(asset.gates.map { it.id }).containsExactly("attach_window", "roaming_foreign_plmn")
    }

    @Test
    fun `a missing required capability blocks the analyzer and names its reason`() {
        val compiled = BundledAnalyzers.compile(STEM, mapOf(ImsiExposureRatioAnalyzer.ID to analyzer))
        checkUnavailableStates(compiled, ImsiExposureRatioAnalyzer.ID)
    }

    @Test
    fun `every fixture replays through the real lane with its expected findings`() {
        val compiled = BundledAnalyzers.compile(STEM, mapOf(ImsiExposureRatioAnalyzer.ID to analyzer))
        val names = AnalyzerFixtures.dir(ImsiExposureRatioAnalyzer.ID).toFile().list().orEmpty()
            .filter { it.endsWith(".events.jsonl") }
            .map { it.removeSuffix(".events.jsonl") }
        assertThat(names)
            .containsAtLeast("burst_above_baseline", "two_exposures_only", "usual_rate", "monitoring_gap_in_window")
        for (name in names) {
            val result = replayFixture(compiled, ImsiExposureRatioAnalyzer.ID, name, endNs = END_S * SECOND)
            for (finding in result.findings) {
                assertWithMessage(name).that(finding.signalClass).isEqualTo(SignalClass.MEDIUM)
                assertWithMessage(name).that(finding.rateBased).isTrue()
            }
        }
    }

    private companion object {
        const val STEM = "imsi-exposure-ratio"

        /** The setup length that the reference profile gives. */
        const val SETUP_LENGTH = 53

        /** The setup log code that the Qualcomm chipset data gives. */
        const val SETUP_LOG_CODE = 0xB821
        const val SECOND = 1_000_000_000L
        const val HOUR_S = 3_600L
        const val START_S = 10 * HOUR_S + 10
        const val END_S = 11 * HOUR_S + 1
    }
}
