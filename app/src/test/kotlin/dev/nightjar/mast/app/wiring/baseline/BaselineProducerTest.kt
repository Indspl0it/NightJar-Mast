package dev.nightjar.mast.app.wiring.baseline

import dev.nightjar.mast.core.api.model.detection.Incident
import dev.nightjar.mast.core.api.model.detection.IncidentId
import dev.nightjar.mast.core.api.model.detection.IncidentType
import dev.nightjar.mast.core.api.model.detection.UserVerdict
import dev.nightjar.mast.core.api.model.detection.Verdict
import dev.nightjar.mast.core.api.read.IncidentChange
import dev.nightjar.mast.core.api.read.IncidentUpdate
import dev.nightjar.mast.dal.api.model.Plmn
import dev.nightjar.mast.dal.api.plugin.SimSlot
import dev.nightjar.mast.detection.analyzers.common.ModemSubsystems
import java.util.Optional
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import nightjar.contract.v1.Confidence
import nightjar.contract.v1.IdentityRequested
import nightjar.contract.v1.IdentityType
import nightjar.contract.v1.ModemCrash
import nightjar.contract.v1.MonitoringGap
import nightjar.contract.v1.NormalizedEvent
import nightjar.contract.v1.RejectReceived
import nightjar.contract.v1.RrcEventObserved
import org.junit.Test
import dev.nightjar.mast.baseline.stats.BaselineKey as StatsKey

class BaselineProducerTest {
    private sealed interface Call {
        data class Count(val key: String, val atMs: Long, val amount: Long) : Call
        data class Trials(val key: String, val atMs: Long, val successes: Long, val trials: Long) : Call
        data class Exposure(val key: String, val fromMs: Long, val toMs: Long) : Call
        data class Opened(val hash: String, val id: Long) : Call
        data class Closed(val hash: String, val id: Long, val verdict: Verdict?) : Call
        data object Reconciled : Call
    }

    private val calls = mutableListOf<Call>()
    private val sink = object : BaselineSink {
        override fun addCount(key: StatsKey, atMs: Long, amount: Long) {
            calls += Call.Count(name(key), atMs, amount)
        }

        override fun addTrials(key: StatsKey, atMs: Long, successes: Long, trials: Long) {
            calls += Call.Trials(name(key), atMs, successes, trials)
        }

        override fun addExposure(key: StatsKey, fromMs: Long, toMs: Long) {
            calls += Call.Exposure(name(key), fromMs, toMs)
        }

        override fun incidentOpened(iccidHash: String, id: IncidentId) {
            calls += Call.Opened(iccidHash, id.value)
        }

        override fun incidentClosed(iccidHash: String, id: IncidentId, verdict: Verdict?) {
            calls += Call.Closed(iccidHash, id.value, verdict)
        }

        override fun incidentsReconciled() {
            calls += Call.Reconciled
        }
    }

    private val hashes = mutableMapOf(0 to SIM_A)
    private val plmns = mutableMapOf(0 to PLMN)
    private var names: Optional<ModemSubsystems> = Optional.of(ModemSubsystems { setOf("mss") })

    private fun producer() = BaselineProducer(
        sink = sink,
        hashOf = { slot -> hashes[slot.index] },
        servingPlmn = { slot, _ -> plmns[slot.index] },
        modemSubsystems = names,
    )

    /** The key text with the hash and network, for example `001-01/crashes_per_week`. */
    private fun name(key: StatsKey) = "${key.iccidHash.take(4)}/${key.operatorPlmn}/${key.metric.key}"

    private fun event(
        atMs: Long,
        sim: Int = 0,
        confidence: Confidence = Confidence.CONFIDENCE_HIGH,
    ) = NormalizedEvent(
        seq = atMs,
        ts_elapsed_ns = atMs * NS,
        ts_wall_ms = T0 + atMs,
        sim = sim,
        confidence = confidence,
    )

    private fun reject(atMs: Long, cause: Int, sim: Int = 0) =
        event(atMs, sim).copy(reject_received = RejectReceived(cause = cause))

    private fun setup(atMs: Long) =
        event(atMs).copy(rrc_event_observed = RrcEventObserved(kind = RrcEventObserved.Kind.KIND_CONNECTION_SETUP))

    private fun identity(atMs: Long, type: IdentityType) =
        event(atMs).copy(identity_requested = IdentityRequested(identity_type = type))

    private fun crash(atMs: Long, subsystem: String = "mss", to: ModemCrash.ModemState = CRASHED) =
        event(atMs, sim = -1).copy(modem_crash = ModemCrash(subsystem = subsystem, to_state = to))

    private fun gap(atMs: Long, fromMs: Long, toMs: Long) = event(atMs, sim = -1).copy(
        monitoring_gap = MonitoringGap(start_elapsed_ns = fromMs * NS, end_elapsed_ns = toMs * NS),
    )

    private fun incident(id: Long, open: Boolean, verdict: Verdict = Verdict.INFO, sims: Set<Int> = setOf(0)) =
        Incident(
            id = IncidentId(id),
            type = IncidentType.FORCED_2G,
            verdict = verdict,
            verdictBeforeGates = verdict,
            sims = sims.map { SimSlot(it) }.toSet(),
            cells = emptyList(),
            startNs = 0L,
            endNs = 0L,
            startEpochMs = T0,
            endEpochMs = T0,
            open = open,
            foldCount = 1,
            signals = emptyList(),
            gatesApplied = emptySet(),
            actionsTaken = emptyList(),
            userVerdict = UserVerdict.NONE,
            reviewed = false,
        )

    @Test
    fun `an unknown sim, network, confidence or wall time gives no sample`() {
        val p = producer()
        p.onEvent(reject(1_000, cause = 15, sim = 1))
        plmns.remove(0)
        p.onEvent(reject(2_000, cause = 15))
        plmns[0] = PLMN
        p.onEvent(reject(3_000, cause = 15).copy(confidence = Confidence.CONFIDENCE_LOW))
        p.onEvent(reject(4_000, cause = 15).copy(ts_wall_ms = 0))
        assertTrue(calls.isEmpty())
        assertEquals(3, p.droppedSamples)
    }

    @Test
    fun `rejects count by cause and each cause gets observed time`() {
        val p = producer()
        p.onEvent(reject(1_000, cause = 15))
        p.onEvent(reject(2_000, cause = 0))
        assertEquals<List<Call>>(listOf(Call.Count("$A/rejects_per_hour:cause_15", T0 + 1_000, 1)), calls)
        calls.clear()
        p.tick(T0 + MINUTE, MINUTE * NS)
        p.tick(T0 + 2 * MINUTE, 2 * MINUTE * NS)
        p.tick(T0 + 2 * MINUTE + GRACE, (2 * MINUTE + GRACE) * NS)
        val exposed = calls.filterIsInstance<Call.Exposure>().map { it.key }.toSet()
        assertEquals(setOf("$A/crashes_per_week", "$A/rejects_per_hour:cause_15"), exposed)
    }

    @Test
    fun `a connection is one trial and a permanent identity request in it is a success`() {
        val p = producer()
        p.onEvent(setup(1_000))
        p.onEvent(identity(2_000, IdentityType.IDENTITY_TYPE_IMSI))
        p.onEvent(setup(10_000))
        p.onEvent(identity(11_000, IdentityType.IDENTITY_TYPE_TMSI))
        p.onEvent(setup(20_000))
        p.onEvent(reject(21_000, cause = 9))
        p.tick(T0 + 20_000 + BaselineProducer.CONNECTION_MAX_MS, 0)
        val trials = calls.filterIsInstance<Call.Trials>()
        assertEquals(
            listOf(
                Call.Trials("$A/$EXPOSURE", T0 + 1_000, 1, 1),
                Call.Trials("$A/$EXPOSURE", T0 + 10_000, 0, 1),
                Call.Trials("$A/$EXPOSURE", T0 + 20_000, 1, 1),
            ),
            trials,
        )
    }

    @Test
    fun `a modem crash counts once for each present sim and other subsystems do not`() {
        hashes[1] = SIM_B
        plmns[1] = PLMN
        val p = producer()
        p.onEvent(crash(1_000))
        p.onEvent(crash(2_000, to = ModemCrash.ModemState.MODEM_STATE_OFFLINE))
        p.onEvent(crash(3_000, subsystem = "adsp"))
        assertEquals<List<Call>>(
            listOf(
                Call.Count("$A/crashes_per_week", T0 + 1_000, 1),
                Call.Count("$B/crashes_per_week", T0 + 1_000, 1),
            ),
            calls,
        )
        names = Optional.empty()
        calls.clear()
        producer().onEvent(crash(4_000))
        assertTrue(calls.isEmpty(), "no modem names: no crash counts")
    }

    @Test
    fun `observed time follows ticks, waits for late gaps and cuts them out`() {
        val p = producer()
        for (minute in 0..20) p.tick(T0 + minute * MINUTE, minute * MINUTE * NS)
        // Each tick writes the minute that just became older than the grace time: minutes 0 to 5.
        val early = calls.filterIsInstance<Call.Exposure>().filter { it.key == "$A/$OBSERVED" }
        val expected = (0L until 5L).map { Call.Exposure("$A/$OBSERVED", T0 + it * MINUTE, T0 + (it + 1) * MINUTE) }
        assertEquals(expected, early)
        calls.clear()
        // A gap from minute 7 to 9 is reported before that time is written: it is cut out.
        p.onEvent(gap(20 * MINUTE, 7 * MINUTE, 9 * MINUTE))
        p.tick(T0 + 21 * MINUTE, 21 * MINUTE * NS)
        p.tick(T0 + 22 * MINUTE, 22 * MINUTE * NS)
        p.tick(T0 + 23 * MINUTE, 23 * MINUTE * NS)
        p.tick(T0 + 24 * MINUTE, 24 * MINUTE * NS)
        p.tick(T0 + 25 * MINUTE, 25 * MINUTE * NS)
        val later = calls.filterIsInstance<Call.Exposure>().filter { it.key == "$A/$OBSERVED" }
        assertEquals(
            listOf(
                Call.Exposure("$A/$OBSERVED", T0 + 5 * MINUTE, T0 + 6 * MINUTE),
                Call.Exposure("$A/$OBSERVED", T0 + 6 * MINUTE, T0 + 7 * MINUTE),
                Call.Exposure("$A/$OBSERVED", T0 + 9 * MINUTE, T0 + 10 * MINUTE),
            ),
            later,
        )
    }

    @Test
    fun `a sim change or a network change observes nothing in between`() {
        val p = producer()
        p.tick(T0, 0)
        hashes[0] = SIM_B
        p.tick(T0 + 11 * MINUTE, 11 * MINUTE * NS)
        plmns[0] = Plmn("001", "02")
        p.tick(T0 + 12 * MINUTE, 12 * MINUTE * NS)
        p.tick(T0 + 40 * MINUTE, 40 * MINUTE * NS)
        val written = calls.filterIsInstance<Call.Exposure>()
        assertTrue(written.none { it.key == "$A/$OBSERVED" })
        assertTrue(written.isNotEmpty())
        assertTrue(written.all { it.fromMs >= T0 + 12 * MINUTE })
    }

    @Test
    fun `a quiet stretch with no tick for hours counts as observed, also while the phone sleeps`() {
        val p = producer()
        p.tick(T0, 0)
        // No event for three hours: the next tick observes all of it. Monitoring runs on in sleep.
        p.tick(T0 + 180 * MINUTE, 180 * MINUTE * NS)
        p.tick(T0 + 190 * MINUTE, 190 * MINUTE * NS)
        val written = calls.filterIsInstance<Call.Exposure>().filter { it.key == "$A/$OBSERVED" }
        assertTrue(written.isNotEmpty())
        assertEquals(T0, written.first().fromMs)
    }

    @Test
    fun `incident sims are held from the open and closed on the same hashes`() {
        hashes[1] = SIM_B
        val p = producer()
        val open = incident(5, open = true, sims = setOf(0, 1))
        p.onIncident(IncidentUpdate(open, IncidentChange.OPENED))
        p.onIncident(IncidentUpdate(open, IncidentChange.UPDATED, Verdict.INFO))
        hashes[0] = SIM_C
        val closed = incident(5, open = false, verdict = Verdict.LIKELY_ATTACK, sims = setOf(0, 1))
        p.onIncident(IncidentUpdate(closed, IncidentChange.CLOSED, Verdict.INFO))
        assertEquals(
            listOf(
                Call.Opened(SIM_A, 5),
                Call.Opened(SIM_B, 5),
                Call.Closed(SIM_A, 5, Verdict.LIKELY_ATTACK),
                Call.Closed(SIM_B, 5, Verdict.LIKELY_ATTACK),
            ),
            calls,
        )
        calls.clear()
        p.onOpenIncidents(listOf(incident(6, open = true), incident(7, open = false)))
        // The open list is complete after the opens, so the sink drops the held samples of an
        // incident that closed while the app did not run.
        assertEquals(listOf(Call.Opened(SIM_C, 6), Call.Reconciled), calls)
    }

    @Test
    fun anEmptyOpenListStillReconcilesSoSavedHeldSamplesOfClosedIncidentsAreDropped() {
        val p = producer()

        p.onOpenIncidents(emptyList())

        assertEquals(listOf<Call>(Call.Reconciled), calls)
    }

    private companion object {
        const val T0 = 1_795_392_000_000L
        const val NS = 1_000_000L
        const val MINUTE = 60_000L
        const val GRACE = BaselineProducer.GAP_GRACE_MS
        const val SIM_A = "aaaa456789abcdef0123456789abcdef"
        const val SIM_B = "bbbb456789abcdef0123456789abcdef"
        const val SIM_C = "cccc456789abcdef0123456789abcdef"
        const val A = "aaaa/001-01"
        const val B = "bbbb/001-01"
        const val OBSERVED = "crashes_per_week"
        const val EXPOSURE = "identity_exposure_per_connection"
        val PLMN = Plmn("001", "01")
        val CRASHED = ModemCrash.ModemState.MODEM_STATE_CRASHED
    }
}
