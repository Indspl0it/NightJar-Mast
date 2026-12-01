package dev.nightjar.mast.context.gates

import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.context.state.ContextRecords
import dev.nightjar.mast.context.state.Ev
import dev.nightjar.mast.core.api.model.detection.Familiarity
import dev.nightjar.mast.core.api.model.detection.GateId
import dev.nightjar.mast.core.api.model.detection.GateResult
import dev.nightjar.mast.core.api.model.detection.TwoGPresence
import dev.nightjar.mast.dal.api.model.Plmn
import dev.nightjar.mast.dal.api.plugin.SimSlot
import nightjar.contract.v1.NetType
import nightjar.contract.v1.RegistrationState
import nightjar.contract.v1.SimChanged
import org.junit.Test

class ContextGatesTest {
    private val sim0 = SimSlot(0)
    private val sim1 = SimSlot(1)
    private val home = Plmn("001", "01")
    private val other = Plmn("001", "02")
    private val cluster = "lte:001-01:1"

    private val records = ContextRecords(listOf(sim0, sim1))
    private val witnesses = WitnessLog()

    private fun gates(extras: List<ExtraGate> = emptyList()) =
        ContextGateProvider(records, witnesses, extras).gates(sim0)

    private fun GateResult.assertUnknown() {
        assertThat(fired).isFalse()
        assertThat(explanationKey).isEqualTo(GateKeys.UNKNOWN)
    }

    private fun GateResult.assertFired(gate: GateId) {
        assertThat(id).isEqualTo(gate)
        assertThat(fired).isTrue()
        assertThat(explanationKey).isEqualTo(GateKeys.fired(gate))
    }

    private fun GateResult.assertNotFired(gate: GateId) {
        assertThat(id).isEqualTo(gate)
        assertThat(fired).isFalse()
        assertThat(explanationKey).isEqualTo(GateKeys.notFired(gate))
    }

    private fun registerHome(at: Long, sim: Int = 0, plmn: Plmn = home) {
        val state = RegistrationState.State.STATE_REGISTERED_HOME
        records.apply(Ev.registration(at, state, sim, mcc = plmn.mcc, mnc = plmn.mnc))
    }

    // Attach window.

    @Test
    fun `attach window fires within 2 minutes after airplane mode goes off`() {
        records.apply(Ev.radio(T, airplane = false, on = true))
        val result = gates().evaluate(GateId.ATTACH_WINDOW, T + 90 * S)
        result.assertFired(GateId.ATTACH_WINDOW)
        assertThat(result.evidence).containsEntry("trigger", "airplane_off")
        assertThat(result.evidence).containsEntry("age_s", "90")
    }

    @Test
    fun `attach window fires after a SIM insert and in the first 2 minutes after boot`() {
        records.apply(Ev.sim(T, SimChanged.Change.CHANGE_INSERTED))
        gates().evaluate(GateId.ATTACH_WINDOW, T + 10 * S).assertFired(GateId.ATTACH_WINDOW)
        val boot = gates().evaluate(GateId.ATTACH_WINDOW, 30 * S)
        boot.assertFired(GateId.ATTACH_WINDOW)
        assertThat(boot.evidence).containsEntry("trigger", "boot")
    }

    @Test
    fun `attach window does not fire more than 2 minutes after the attach`() {
        records.apply(Ev.radio(T, airplane = false, on = true))
        gates().evaluate(GateId.ATTACH_WINDOW, T + 2 * M + S).assertNotFired(GateId.ATTACH_WINDOW)
        // An event long before the attach is not in its window either.
        gates().evaluate(GateId.ATTACH_WINDOW, T - M).assertNotFired(GateId.ATTACH_WINDOW)
    }

    @Test
    fun `attach window fires for 2 minutes after a return from a signal loss of 30 minutes or more`() {
        registerHome(T)
        records.apply(Ev.registration(T + M, RegistrationState.State.STATE_SEARCHING))
        val returned = T + 31 * M
        registerHome(returned)
        // An event just after the phone came back (for example after a flight) is the harmless
        // case: the gate fires and lowers the verdict.
        val back = gates().evaluate(GateId.ATTACH_WINDOW, returned + M)
        back.assertFired(GateId.ATTACH_WINDOW)
        assertThat(back.evidence).containsEntry("trigger", ContextGates.LONG_DISCONNECT_TRIGGER)
        assertThat(back.evidence).containsEntry("window_min", "2")
        // After the 2 minutes (and the clock skew allowance) the gate does not fire.
        gates().evaluate(GateId.ATTACH_WINDOW, returned + 2 * M + 10 * S).assertNotFired(GateId.ATTACH_WINDOW)
    }

    @Test
    fun `a signal loss shorter than 30 minutes does not open the attach window`() {
        registerHome(T)
        records.apply(Ev.registration(T + M, RegistrationState.State.STATE_SEARCHING))
        val returned = T + 29 * M
        registerHome(returned)
        gates().evaluate(GateId.ATTACH_WINDOW, returned + M).assertNotFired(GateId.ATTACH_WINDOW)
    }

    // Roaming on a foreign network.

    @Test
    fun `roaming foreign network fires when the serving network differs and the roaming flag is set`() {
        records.setHomePlmn(sim0, home)
        val roaming = RegistrationState.State.STATE_REGISTERED_ROAMING
        records.apply(Ev.registration(T, roaming, mcc = "001", mnc = "02", roaming = true))
        val result = gates().evaluate(GateId.ROAMING_FOREIGN_PLMN, T + S)
        result.assertFired(GateId.ROAMING_FOREIGN_PLMN)
        assertThat(result.evidence.values).doesNotContain("01")
    }

    @Test
    fun `roaming foreign network does not fire on the home network or without the roaming flag`() {
        records.setHomePlmn(sim0, home)
        registerHome(T)
        gates().evaluate(GateId.ROAMING_FOREIGN_PLMN, T + S).assertNotFired(GateId.ROAMING_FOREIGN_PLMN)
        // Another network without the roaming flag: not roaming.
        registerHome(T + S, plmn = other)
        gates().evaluate(GateId.ROAMING_FOREIGN_PLMN, T + 2 * S).assertNotFired(GateId.ROAMING_FOREIGN_PLMN)
    }

    @Test
    fun `roaming foreign network is unknown without the home network`() {
        registerHome(T, plmn = other)
        gates().evaluate(GateId.ROAMING_FOREIGN_PLMN, T + S).assertUnknown()
    }

    // 2G is normal here.

    @Test
    fun `two g normal here fires when the learner reports it`() {
        records.setTwoGPresence(sim0, TwoGPresence.TWO_G_NORMAL_HERE, T)
        gates().evaluate(GateId.TWO_G_NORMAL_HERE, T + M).assertFired(GateId.TWO_G_NORMAL_HERE)
    }

    @Test
    fun `two g normal here never fires when not learned or unknown`() {
        gates().evaluate(GateId.TWO_G_NORMAL_HERE, T).assertUnknown()
        records.setTwoGPresence(sim0, TwoGPresence.NOT_LEARNED, T)
        val result = gates().evaluate(GateId.TWO_G_NORMAL_HERE, T + M)
        result.assertNotFired(GateId.TWO_G_NORMAL_HERE)
        assertThat(result.evidence).containsEntry("presence", "not_learned")
        // A learned value older than 10 minutes is stale, so it is unknown.
        records.setTwoGPresence(sim0, TwoGPresence.TWO_G_NORMAL_HERE, T)
        gates().evaluate(GateId.TWO_G_NORMAL_HERE, T + 11 * M).assertUnknown()
    }

    // Coverage hole.

    private fun weakThenLoss(sim: Int, rsrp: Int, lossAt: Long) {
        for (back in listOf(5L, 4L, 3L)) records.apply(Ev.cell(lossAt - back * M, rsrp = rsrp, sim = sim))
        records.apply(Ev.netType(lossAt, NetType.NET_TYPE_LTE, NetType.NET_TYPE_GSM, sim = sim))
    }

    @Test
    fun `coverage hole fires when both SIMs lose 4G within 60 seconds after a weak signal`() {
        weakThenLoss(sim = 0, rsrp = -115, lossAt = T)
        weakThenLoss(sim = 1, rsrp = -118, lossAt = T + 30 * S)
        val result = gates().evaluate(GateId.COVERAGE_HOLE, T + 40 * S)
        result.assertFired(GateId.COVERAGE_HOLE)
        assertThat(result.evidence).containsEntry("loss_gap_s", "30")
        assertThat(result.evidence).containsEntry("rsrp_mean_dbm", "-115")
        assertThat(result.evidence).containsEntry("other_rsrp_mean_dbm", "-118")
    }

    @Test
    fun `coverage hole does not fire with a good signal or losses far apart`() {
        weakThenLoss(sim = 0, rsrp = -95, lossAt = T)
        weakThenLoss(sim = 1, rsrp = -118, lossAt = T + 30 * S)
        val good = gates().evaluate(GateId.COVERAGE_HOLE, T + 40 * S)
        good.assertNotFired(GateId.COVERAGE_HOLE)
        assertThat(good.evidence).containsEntry("reason", "signal_good")

        val apart = ContextRecords(listOf(sim0, sim1))
        for (back in listOf(5L, 4L, 3L)) {
            apart.apply(Ev.cell(T - back * M, rsrp = -115, sim = 0))
            apart.apply(Ev.cell(T - back * M, rsrp = -115, sim = 1))
        }
        apart.apply(Ev.netType(T, NetType.NET_TYPE_LTE, NetType.NET_TYPE_GSM, sim = 0))
        apart.apply(Ev.netType(T + 2 * M, NetType.NET_TYPE_LTE, NetType.NET_TYPE_GSM, sim = 1))
        val far = ContextGateProvider(apart, witnesses).gates(sim0).evaluate(GateId.COVERAGE_HOLE, T + 3 * M)
        far.assertNotFired(GateId.COVERAGE_HOLE)
    }

    @Test
    fun `coverage hole does not fire on a phone with one SIM`() {
        val single = ContextRecords(listOf(sim0))
        for (back in listOf(5L, 4L, 3L)) single.apply(Ev.cell(T - back * M, rsrp = -120))
        single.apply(Ev.netType(T, NetType.NET_TYPE_LTE, NetType.NET_TYPE_GSM))
        val result = ContextGateProvider(single, witnesses).gates(sim0).evaluate(GateId.COVERAGE_HOLE, T + S)
        result.assertNotFired(GateId.COVERAGE_HOLE)
        assertThat(result.evidence).containsEntry("reason", "one_sim")
    }

    // Second SIM witness.

    @Test
    fun `second SIM witness fires when the other operator saw the same tag on the same cluster`() {
        registerHome(T)
        witnesses.record(BehaviourObservation(sim1, other, "downgrade", cluster, T + M))
        val result = gates().evaluate(GateId.SECOND_SIM_WITNESS, T + 2 * M, GateSubject(listOf("downgrade"), cluster))
        result.assertFired(GateId.SECOND_SIM_WITNESS)
        assertThat(result.evidence).containsEntry("witness_sim", "1")
        assertThat(result.evidence).containsEntry("delta_s", "60")
    }

    @Test
    fun `second SIM witness does not fire for the same operator, another cluster or a late observation`() {
        registerHome(T)
        val subject = GateSubject(listOf("downgrade"), cluster)
        witnesses.record(BehaviourObservation(sim1, home, "downgrade", cluster, T))
        witnesses.record(BehaviourObservation(sim1, other, "downgrade", "lte:001-02:9", T))
        witnesses.record(BehaviourObservation(sim1, other, "downgrade", cluster, T + 6 * M))
        witnesses.record(BehaviourObservation(sim0, other, "downgrade", cluster, T))
        gates().evaluate(GateId.SECOND_SIM_WITNESS, T, subject).assertNotFired(GateId.SECOND_SIM_WITNESS)
    }

    @Test
    fun `second SIM witness is unknown without a subject or without the own network`() {
        gates().evaluate(GateId.SECOND_SIM_WITNESS, T).assertUnknown()
        gates().evaluate(GateId.SECOND_SIM_WITNESS, T, GateSubject(listOf("downgrade"), cluster)).assertUnknown()
    }

    // Home network, recent long disconnection, familiar area.

    @Test
    fun `home network fires on the home network only`() {
        records.setHomePlmn(sim0, home)
        registerHome(T)
        gates().evaluate(GateId.HOME_NETWORK, T + S).assertFired(GateId.HOME_NETWORK)
        registerHome(T + S, plmn = other)
        gates().evaluate(GateId.HOME_NETWORK, T + 2 * S).assertNotFired(GateId.HOME_NETWORK)
    }

    @Test
    fun `not recent long disconnect fires without a recent long disconnection`() {
        registerHome(T)
        gates().evaluate(GateId.NOT_RECENT_LONG_DISCONNECT, T + M).assertFired(GateId.NOT_RECENT_LONG_DISCONNECT)
    }

    @Test
    fun `not recent long disconnect does not fire after a long disconnection`() {
        registerHome(T)
        records.apply(Ev.registration(T + M, RegistrationState.State.STATE_SEARCHING))
        registerHome(T + 31 * M)
        gates().evaluate(GateId.NOT_RECENT_LONG_DISCONNECT, T + 33 * M)
            .assertNotFired(GateId.NOT_RECENT_LONG_DISCONNECT)
        // 10 minutes after the reconnection the gate fires again.
        gates().evaluate(GateId.NOT_RECENT_LONG_DISCONNECT, T + 42 * M)
            .assertFired(GateId.NOT_RECENT_LONG_DISCONNECT)
    }

    @Test
    fun `not recent long disconnect is unknown without events`() {
        gates().evaluate(GateId.NOT_RECENT_LONG_DISCONNECT, T).assertUnknown()
    }

    @Test
    fun `familiar area fires for a known area and not for a new one`() {
        records.setFamiliarity(sim0, Familiarity(cellDaysSeen = 5, familiarArea = true, familiarWifiInRange = false), T)
        val known = gates().evaluate(GateId.FAMILIAR_AREA, T + M)
        known.assertFired(GateId.FAMILIAR_AREA)
        assertThat(known.evidence).containsEntry("days_seen", "5")
        val unknownArea = Familiarity(cellDaysSeen = 0, familiarArea = false, familiarWifiInRange = false)
        records.setFamiliarity(sim0, unknownArea, T)
        gates().evaluate(GateId.FAMILIAR_AREA, T + M).assertNotFired(GateId.FAMILIAR_AREA)
    }

    // Travel gates and errors.

    private class FixedGate(override val id: GateId, private val answer: (SimSlot, Long) -> GateResult) : ExtraGate {
        override fun evaluate(sim: SimSlot, atElapsedNs: Long): GateResult = answer(sim, atElapsedNs)
    }

    @Test
    fun `travel gates come from the extra gates and are unknown without one`() {
        gates().evaluate(GateId.ARRIVAL, T).assertUnknown()
        val arrival = FixedGate(GateId.ARRIVAL) { _, _ -> GateResult(GateId.ARRIVAL, true, "gate_arrival", emptyMap()) }
        assertThat(gates(listOf(arrival)).evaluate(GateId.ARRIVAL, T).fired).isTrue()
        gates(listOf(arrival)).evaluate(GateId.INFLIGHT_MARITIME, T).assertUnknown()
    }

    @Test
    fun `an extra gate never replaces a context gate and its errors read as unknown`() {
        val fake = FixedGate(GateId.HOME_NETWORK) { _, _ -> GateResult(GateId.HOME_NETWORK, true, "x", emptyMap()) }
        gates(listOf(fake)).evaluate(GateId.HOME_NETWORK, T).assertUnknown()
        val failing = FixedGate(GateId.ARRIVAL) { _, _ -> error("broken") }
        gates(listOf(failing)).evaluate(GateId.ARRIVAL, T).assertUnknown()
        val wrongId = FixedGate(GateId.ARRIVAL) { _, _ -> GateResult(GateId.FAMILIAR_AREA, true, "x", emptyMap()) }
        gates(listOf(wrongId)).evaluate(GateId.ARRIVAL, T).assertUnknown()
    }

    @Test
    fun `every gate gives one result in the given order and an unknown slot is unknown`() {
        val all = GateId.entries.toSet()
        assertThat(gates().evaluateAll(all, T).map { it.id }).containsExactlyElementsIn(all).inOrder()
        val slot3 = ContextGateProvider(records, witnesses).gates(SimSlot(3))
        slot3.evaluate(GateId.TWO_G_NORMAL_HERE, T).assertUnknown()
    }

    @Test(expected = IllegalArgumentException::class)
    fun `the device slot has no gates`() {
        ContextGateProvider(records, witnesses).gates(SimSlot.DEVICE)
    }
}
