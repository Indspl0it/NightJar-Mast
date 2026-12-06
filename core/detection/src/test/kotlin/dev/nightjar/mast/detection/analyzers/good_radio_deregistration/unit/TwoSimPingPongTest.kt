package dev.nightjar.mast.detection.analyzers.good_radio_deregistration.unit

import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.core.api.model.detection.Finding
import dev.nightjar.mast.core.api.model.detection.SimContext
import dev.nightjar.mast.core.api.model.detection.SimContextSummary
import dev.nightjar.mast.dal.api.plugin.SimSlot
import dev.nightjar.mast.detection.analyzers.good_radio_deregistration.GoodRadioDeregistrationAnalyzer
import dev.nightjar.mast.detection.analyzers.sim_invalid_lockout.SimInvalidLockoutAnalyzer
import dev.nightjar.mast.detection.runtime.exec.simContext
import nightjar.contract.v1.CellKey
import nightjar.contract.v1.CellObserved
import nightjar.contract.v1.Confidence
import nightjar.contract.v1.EnforcementEvent
import nightjar.contract.v1.NetType
import nightjar.contract.v1.NormalizedEvent
import nightjar.contract.v1.RegistrationState
import nightjar.contract.v1.Source
import org.junit.Test

// Synthetic test data only: test network 001-01, made-up cells, no identities.

/**
 * Two SIMs, one lane each, as the detection scheduler runs them: an event of SIM n goes to lane n
 * only, and a device-wide event (SIM -1) goes to every open SIM lane. NightJar cycles the radio of
 * one SIM and the other SIM drops while the signal is strong, then the loop would go the other
 * way. The runtime publishes the radio change of one SIM as the event of that SIM and as a
 * device-wide copy, so no lane reads the loss as an attack.
 */
class TwoSimPingPongTest {
    private class Lane(val sim: Int) {
        var context: SimContext = simContext(SimSlot(sim))
        val goodRadio = GoodRadioDeregistrationAnalyzer()
        var goodRadioState: ByteArray = goodRadio.initialState()
        val lockout = SimInvalidLockoutAnalyzer()
        var lockoutState: ByteArray = lockout.initialState()
        val findings = ArrayList<Finding>()
    }

    private val lanes = listOf(Lane(0), Lane(1))
    private var seq = 0L

    private fun base(s: Long, sim: Int, source: Source = Source.SOURCE_QMI): NormalizedEvent {
        seq++
        return NormalizedEvent(
            seq = seq,
            ts_elapsed_ns = s * NS,
            sim = sim,
            source = source,
            confidence = Confidence.CONFIDENCE_MEDIUM,
            backend = "qualcomm",
            ts_wall_ms = BASE_WALL_MS + s * 1_000L,
            schema_minor = 1,
        )
    }

    private fun registration(s: Long, sim: Int, state: RegistrationState.State) = base(s, sim).copy(
        registration_state = RegistrationState(
            state = state,
            net_type = NetType.NET_TYPE_LTE,
            plmn_mcc = "001",
            plmn_mnc = "01",
            sim_present = true,
        ),
    )

    private fun signal(s: Long, sim: Int, rsrp: Int) = base(s, sim).copy(
        cell_observed = CellObserved(cell = CELL, serving = true, registered = true, rsrp = rsrp),
    )

    private fun cycleOf(s: Long, sim: Int, deviceWide: Boolean): List<NormalizedEvent> {
        val own = base(s, sim, Source.SOURCE_APP).copy(
            enforcement_event = EnforcementEvent(
                feature_id = "fast_reregister",
                action_id = "fast_reregister",
                txn_id = 9,
                phase = EnforcementEvent.Phase.PHASE_COMMITTED,
                target = "fast_reregister/sim$sim",
            ),
        )
        return if (deviceWide) listOf(own, own.copy(seq = own.seq + 1000, sim = DEVICE)) else listOf(own)
    }

    /** The routing of the scheduler: a SIM event to its lane, a device-wide event to every lane. */
    private fun send(event: NormalizedEvent) {
        for (lane in lanes) {
            if (event.sim != lane.sim && event.sim != DEVICE) continue
            val good = lane.goodRadio.onEvent(event, lane.context, lane.goodRadioState, event.ts_elapsed_ns)
            lane.goodRadioState = good.state
            lane.findings += good.findings
            val lock = lane.lockout.onEvent(event, lane.context, lane.lockoutState, event.ts_elapsed_ns)
            lane.lockoutState = lock.state
            lane.findings += lock.findings
        }
    }

    private fun warmUp() {
        for (sim in 0..1) send(registration(0, sim, RegistrationState.State.STATE_REGISTERED_HOME))
        for (t in listOf(100L, 110L, 120L)) for (sim in 0..1) send(signal(t, sim, -85))
    }

    @Test
    fun `a radio cycle of one SIM does not make the other SIM drop an attack`() {
        warmUp()

        cycleOf(121, sim = 0, deviceWide = true).forEach(::send)
        // SIM 1 drops while SIM 0 re-registers, then SIM 0 drops again.
        send(registration(125, 1, RegistrationState.State.STATE_NO_SERVICE))
        send(registration(130, 0, RegistrationState.State.STATE_NO_SERVICE))
        // Both losses last longer than the minimum duration of 60 s, so a finding could come now.
        for (sim in 0..1) send(registration(200, sim, RegistrationState.State.STATE_REGISTERED_HOME))

        assertThat(lanes.flatMap { it.findings }).isEmpty()
    }

    @Test
    fun `the ping-pong of two SIMs makes no finding and so asks for no second cycle`() {
        warmUp()
        var plannedCycles = 0

        // SIM 0 cycles. SIM 1 drops. A reaction to that drop would cycle SIM 1, and so on.
        cycleOf(121, sim = 0, deviceWide = true).forEach(::send)
        plannedCycles++
        send(registration(125, 1, RegistrationState.State.STATE_NO_SERVICE))
        // The loss of SIM 1 is judged by its next event, after the minimum duration.
        send(registration(190, 1, RegistrationState.State.STATE_REGISTERED_HOME))
        if (lanes[1].findings.isNotEmpty()) {
            plannedCycles++
            cycleOf(191, sim = 1, deviceWide = true).forEach(::send)
        }
        send(registration(200, 0, RegistrationState.State.STATE_NO_SERVICE))
        send(registration(266, 0, RegistrationState.State.STATE_REGISTERED_HOME))
        if (lanes[0].findings.isNotEmpty()) plannedCycles++

        assertThat(plannedCycles).isEqualTo(1)
    }

    @Test
    fun `without the device-wide copy the other SIM raises the loss, which is the loop`() {
        warmUp()

        cycleOf(121, sim = 0, deviceWide = false).forEach(::send)
        send(registration(125, 1, RegistrationState.State.STATE_NO_SERVICE))
        send(registration(190, 1, RegistrationState.State.STATE_REGISTERED_HOME))

        assertThat(lanes[1].findings.map { it.analyzerId }).contains("good_radio_deregistration")
    }

    @Test
    fun `with the other SIM in service the loss of one SIM is not reported, also without the device-wide copy`() {
        // The lane context shows the other SIM as registered: one network outage, not a wide loss.
        for (lane in lanes) {
            val other = SimContextSummary(
                SimSlot(1 - lane.sim), null, null, null, null, RegistrationState.State.STATE_REGISTERED_HOME, roaming = false,
            )
            lane.context = lane.context.copy(otherSim = other)
        }
        warmUp()

        cycleOf(121, sim = 0, deviceWide = false).forEach(::send)
        send(registration(125, 1, RegistrationState.State.STATE_NO_SERVICE))
        send(registration(190, 1, RegistrationState.State.STATE_REGISTERED_HOME))

        assertThat(lanes.flatMap { it.findings }).isEmpty()
    }

    @Test
    fun `a real loss long after the cycle is still reported on both SIMs`() {
        warmUp()
        cycleOf(121, sim = 0, deviceWide = true).forEach(::send)

        // The action window ends: a loss with a strong signal must still be found.
        for (t in listOf(300L, 310L, 320L)) for (sim in 0..1) send(signal(t, sim, -85))
        send(registration(325, 1, RegistrationState.State.STATE_NO_SERVICE))
        send(registration(390, 1, RegistrationState.State.STATE_REGISTERED_HOME))

        assertThat(lanes[1].findings.map { it.analyzerId }).contains("good_radio_deregistration")
    }

    private companion object {
        const val DEVICE = -1
        const val NS = 1_000_000_000L
        const val BASE_WALL_MS = 1_700_000_000_000L
        val CELL = CellKey(net_type = NetType.NET_TYPE_LTE, mcc = "001", mnc = "01", tac_or_lac = 1, cell_id = 256)
    }
}
