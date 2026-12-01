package dev.nightjar.mast.replay.conformance.gates

import com.google.common.truth.Truth.assertThat
import com.google.common.truth.Truth.assertWithMessage
import dev.nightjar.mast.context.gates.ContextGates
import dev.nightjar.mast.context.gates.GateKeys
import dev.nightjar.mast.context.gates.GateTiming
import dev.nightjar.mast.context.gates.WitnessLog
import dev.nightjar.mast.context.state.ContextRecords
import dev.nightjar.mast.context.state.ContextSnapshot
import dev.nightjar.mast.context.state.ContextSnapshotStore
import dev.nightjar.mast.context.state.ContextTiming
import dev.nightjar.mast.core.api.model.detection.GateId
import dev.nightjar.mast.core.api.model.detection.GateResult
import dev.nightjar.mast.core.api.model.detection.TwoGPresence
import dev.nightjar.mast.dal.api.model.Plmn
import dev.nightjar.mast.dal.api.plugin.SimSlot
import dev.nightjar.mast.replay.conformance.ConfigYaml
import dev.nightjar.mast.replay.conformance.int
import dev.nightjar.mast.replay.conformance.map
import dev.nightjar.mast.replay.conformance.text
import dev.nightjar.mast.replay.conformance.texts
import kotlinx.coroutines.test.runTest
import nightjar.contract.v1.CellKey
import nightjar.contract.v1.CellObserved
import nightjar.contract.v1.Confidence
import nightjar.contract.v1.ModemCrash
import nightjar.contract.v1.NetType
import nightjar.contract.v1.NetTypeChanged
import nightjar.contract.v1.NormalizedEvent
import nightjar.contract.v1.RadioPowerChanged
import nightjar.contract.v1.RegistrationState
import nightjar.contract.v1.SimChanged
import nightjar.contract.v1.Source
import org.junit.Test

/**
 * Drives the real context gates (context records, reducer and gate checks) through the scenarios of
 * the shipped `context-gates.yaml`: what opens each gate, when it goes back to normal, how unknown
 * context reads, and the save and restore of the context across an app restart.
 *
 * The gate engine has no settings to reload: its limits are constants. So this test checks that the
 * constants agree with the file where both name a value, and the scenarios use the engine as it is.
 *
 * Synthetic data only: test network 001-01 as home, 002-01 as a foreign network, made-up cells.
 */
class GateEngineConformanceTest {
    private val gates = ConfigYaml.read("context-gates").map("gates")

    @Test
    fun `every gate of the file is a gate that the context evaluates`() {
        val evaluated = GateKeys.CONTEXT_GATES.map { it.id }
        for (name in gates.keys - LONG_DISCONNECTION) {
            assertWithMessage(name).that(evaluated).contains(name)
        }
        // The long disconnection is not a gate of its own: it opens the attach window.
        assertThat(gates.map(LONG_DISCONNECTION).text("opens")).isEqualTo("attach_window")
    }

    @Test
    fun `the attach window lasts as long as the file says`() {
        val attach = gates.map("attach_window")
        assertThat(seconds(attach.text("duration")) * GateTiming.SECOND_NS).isEqualTo(GateTiming.ATTACH_WINDOW_NS)
        assertThat(attach.texts("opened_by")).containsExactly(
            "boot", "airplane_mode_off", "sim_insert", "modem_restart", "long_disconnection_end",
        ).inOrder()
    }

    @Test
    fun `each start event opens the attach window, and it closes again after 2 minutes`() {
        val starts = mapOf(
            "airplane_mode_off" to event(T0).copy(radio_power_changed = AIRPLANE_OFF),
            "sim_insert" to event(T0).copy(sim_changed = SimChanged(change = SimChanged.Change.CHANGE_INSERTED)),
            "modem_restart" to event(T0).copy(
                modem_crash = ModemCrash(
                    from_state = ModemCrash.ModemState.MODEM_STATE_CRASHED,
                    to_state = ModemCrash.ModemState.MODEM_STATE_RUNNING,
                ),
            ),
        )
        for ((name, start) in starts) {
            val context = Context()
            context.apply(start)

            val inside = context.check(GateId.ATTACH_WINDOW, T0 + MINUTE_NS)
            assertWithMessage(name).that(inside.fired).isTrue()
            assertWithMessage(name).that(inside.evidence["age_s"]).isEqualTo("60")
            // Back to normal: after the window and the clock skew allowance the gate does not fire.
            val after = context.check(GateId.ATTACH_WINDOW, T0 + GateTiming.ATTACH_WINDOW_NS + 10 * SECOND_NS)
            assertWithMessage(name).that(after.fired).isFalse()
            assertWithMessage(name).that(after.explanationKey).isEqualTo(GateKeys.notFired(GateId.ATTACH_WINDOW))
        }

        // The first 2 minutes after boot are an attach window without any event.
        val boot = Context().check(GateId.ATTACH_WINDOW, MINUTE_NS)
        assertThat(boot.fired).isTrue()
        assertThat(boot.evidence["trigger"]).isEqualTo("boot")
    }

    @Test
    fun `3 hours without service open the attach window when service returns`() {
        val context = Context()
        context.apply(registration(T0, RegistrationState.State.STATE_REGISTERED_HOME, HOME))
        context.apply(registration(T0 + MINUTE_NS, RegistrationState.State.STATE_NO_SERVICE))
        val back = T0 + MINUTE_NS + 3 * HOUR_NS
        context.apply(registration(back, RegistrationState.State.STATE_REGISTERED_HOME, HOME))

        assertThat(gates.map(LONG_DISCONNECTION).text("min_no_service")).isEqualTo("30m")
        val result = context.check(GateId.ATTACH_WINDOW, back + MINUTE_NS)
        assertThat(result.fired).isTrue()
        assertThat(result.evidence["trigger"]).isEqualTo(ContextGates.LONG_DISCONNECT_TRIGGER)

        // Before the loss the window was closed.
        assertThat(context.check(GateId.ATTACH_WINDOW, T0 + 30 * SECOND_NS).fired).isFalse()
        // The window after the return is the same 2 minutes as after an attach.
        val after = back + GateTiming.ATTACH_WINDOW_NS + 10 * SECOND_NS
        assertThat(context.check(GateId.ATTACH_WINDOW, after).fired).isFalse()
    }

    @Test
    fun `a long disconnection is as long as the file says, and a shorter loss opens no window`() {
        val minimumNs = seconds(gates.map(LONG_DISCONNECTION).text("min_no_service")) * SECOND_NS
        assertThat(ContextTiming.LONG_DISCONNECT_NS).isEqualTo(minimumNs)

        for ((lossNs, opens) in listOf(minimumNs - SECOND_NS to false, minimumNs to true)) {
            val context = Context()
            context.apply(registration(T0, RegistrationState.State.STATE_REGISTERED_HOME, HOME))
            context.apply(registration(T0 + MINUTE_NS, RegistrationState.State.STATE_NO_SERVICE))
            val back = T0 + MINUTE_NS + lossNs
            context.apply(registration(back, RegistrationState.State.STATE_REGISTERED_HOME, HOME))
            val result = context.check(GateId.ATTACH_WINDOW, back + MINUTE_NS)
            assertWithMessage("loss of ${lossNs / SECOND_NS} s").that(result.fired).isEqualTo(opens)
        }
    }

    @Test
    fun `the roaming gate needs a foreign network and the roaming state, and unknown never fires`() {
        val roaming = gates.map("roaming_foreign_plmn")
        assertThat(roaming.text("tower_plmn_not_home")).isEqualTo("true")
        assertThat(roaming.text("service_state_roaming")).isEqualTo("true")

        val context = Context()
        // No home network known yet.
        context.apply(registration(T0, RegistrationState.State.STATE_REGISTERED_ROAMING, FOREIGN, roaming = true))
        assertThat(context.check(GateId.ROAMING_FOREIGN_PLMN, T0).explanationKey).isEqualTo(GateKeys.UNKNOWN)

        context.records.setHomePlmn(SIM_0, HOME)
        assertThat(context.check(GateId.ROAMING_FOREIGN_PLMN, T0).fired).isTrue()

        // A foreign network without the roaming state does not fire.
        context.apply(registration(T0 + MINUTE_NS, RegistrationState.State.STATE_REGISTERED_HOME, FOREIGN))
        assertThat(context.check(GateId.ROAMING_FOREIGN_PLMN, T0 + MINUTE_NS).fired).isFalse()

        // The roaming flag on the home network does not fire.
        val homeWithFlag =
            registration(T0 + 2 * MINUTE_NS, RegistrationState.State.STATE_REGISTERED_HOME, HOME, roaming = true)
        context.apply(homeWithFlag)
        assertThat(context.check(GateId.ROAMING_FOREIGN_PLMN, T0 + 2 * MINUTE_NS).fired).isFalse()

        // Back home: the gate is back to normal. Much later the values are stale, so it is unknown.
        context.apply(registration(T0 + 3 * MINUTE_NS, RegistrationState.State.STATE_REGISTERED_HOME, HOME))
        val home = context.check(GateId.ROAMING_FOREIGN_PLMN, T0 + 3 * MINUTE_NS)
        assertThat(home.fired).isFalse()
        assertThat(home.explanationKey).isEqualTo(GateKeys.notFired(GateId.ROAMING_FOREIGN_PLMN))
        assertThat(context.check(GateId.ROAMING_FOREIGN_PLMN, T0 + 3 * MINUTE_NS + HOUR_NS).explanationKey)
            .isEqualTo(GateKeys.UNKNOWN)
    }

    @Test
    fun `the 2G gate fires only where 2G is learned as normal`() {
        val twoG = gates.map("two_g_normal_here")
        assertThat(twoG.text("learned_state")).isEqualTo(TwoGPresence.TWO_G_NORMAL_HERE.id)
        assertThat(twoG.texts("tags")).containsExactly("downgrade")

        val context = Context()
        assertThat(context.check(GateId.TWO_G_NORMAL_HERE, T0).explanationKey).isEqualTo(GateKeys.UNKNOWN)

        context.records.setTwoGPresence(SIM_0, TwoGPresence.TWO_G_NORMAL_HERE, T0)
        assertThat(context.check(GateId.TWO_G_NORMAL_HERE, T0).fired).isTrue()

        context.records.setTwoGPresence(SIM_0, TwoGPresence.NOT_LEARNED, T0 + MINUTE_NS)
        assertThat(context.check(GateId.TWO_G_NORMAL_HERE, T0 + MINUTE_NS).fired).isFalse()
    }

    @Test
    fun `the coverage gate fires when both SIMs lose 4G with weak signal within 30 seconds`() {
        val coverage = gates.map("coverage_hole")
        assertThat(coverage.text("both_sims")).isEqualTo("true")
        assertThat(coverage.int("median_rsrp_below_dbm")).isEqualTo(GateTiming.COVERAGE_RSRP_DBM)

        val weak = Context(listOf(SIM_0, SIM_1))
        weak.loseLteAfter(SIM_0, rsrp = -118, lossAt = T0)
        weak.loseLteAfter(SIM_1, rsrp = -120, lossAt = T0 + 20 * SECOND_NS)
        val fired = weak.check(GateId.COVERAGE_HOLE, T0 + 25 * SECOND_NS)
        assertThat(fired.fired).isTrue()
        assertThat(fired.evidence["loss_gap_s"]).isEqualTo("20")

        // A good signal before the loss is not a coverage hole.
        val strong = Context(listOf(SIM_0, SIM_1))
        strong.loseLteAfter(SIM_0, rsrp = -90, lossAt = T0)
        strong.loseLteAfter(SIM_1, rsrp = -92, lossAt = T0 + 20 * SECOND_NS)
        assertThat(strong.check(GateId.COVERAGE_HOLE, T0 + 25 * SECOND_NS).fired).isFalse()

        // A phone with one SIM never has the gate.
        val single = Context(listOf(SIM_0))
        single.loseLteAfter(SIM_0, rsrp = -118, lossAt = T0)
        val one = single.check(GateId.COVERAGE_HOLE, T0 + 25 * SECOND_NS)
        assertThat(one.fired).isFalse()
        assertThat(one.evidence["reason"]).isEqualTo("one_sim")
    }

    @Test
    fun `a context saved before an app restart restores the open attach window`() = runTest {
        val before = Context()
        before.apply(event(T0).copy(radio_power_changed = AIRPLANE_OFF))
        val roaming =
            registration(T0 + SECOND_NS, RegistrationState.State.STATE_REGISTERED_ROAMING, FOREIGN, roaming = true)
        before.apply(roaming)
        val store = MemorySnapshotStore()
        val savedAt = T0 + 2 * SECOND_NS
        before.records.snapshots(WALL_0, savedAt).forEach { store.save(it) }

        // The app starts again 10 seconds later, on the same boot.
        val after = Context()
        val now = savedAt + 10 * SECOND_NS
        assertThat(after.records.restore(store, WALL_0 + 10_000L, now)).containsExactly(SIM_0)
        assertThat(after.check(GateId.ATTACH_WINDOW, now).fired).isTrue()
        assertThat(after.check(GateId.ATTACH_WINDOW, T0 + GateTiming.ATTACH_WINDOW_NS + 10 * SECOND_NS).fired).isFalse()

        // The snapshot never holds the home network: roaming is unknown until it is read again.
        assertThat(after.check(GateId.ROAMING_FOREIGN_PLMN, now).explanationKey).isEqualTo(GateKeys.UNKNOWN)
        after.records.setHomePlmn(SIM_0, HOME)
        assertThat(after.check(GateId.ROAMING_FOREIGN_PLMN, now).fired).isTrue()

        // A snapshot older than the restore limit is not used: the context starts empty.
        val late = Context()
        assertThat(late.records.restore(store, WALL_0 + 120_000L, now)).isEmpty()
        assertThat(late.check(GateId.ROAMING_FOREIGN_PLMN, now).explanationKey).isEqualTo(GateKeys.UNKNOWN)
    }

    /** The context records of the given SIM slots and the gate checks of SIM 0. */
    private class Context(slots: List<SimSlot> = listOf(SIM_0)) {
        val records = ContextRecords(slots)
        private val gateChecks = ContextGates(SIM_0, records, WitnessLog())

        fun apply(event: NormalizedEvent) {
            records.apply(event)
        }

        fun check(gate: GateId, atNs: Long): GateResult = gateChecks.evaluate(gate, atNs)

        /** Three 4G samples at [rsrp] dBm in the minute before [lossAt], then a move to 3G at [lossAt]. */
        fun loseLteAfter(sim: SimSlot, rsrp: Int, lossAt: Long) {
            for (secondsBefore in listOf(50L, 40L, 30L)) {
                apply(
                    event(lossAt - secondsBefore * SECOND_NS, sim).copy(
                        cell_observed = CellObserved(cell = lteCell(sim), serving = true, rsrp = rsrp),
                    ),
                )
            }
            apply(event(lossAt, sim).copy(net_type_changed = NetTypeChanged(to_net_type = NetType.NET_TYPE_UMTS)))
        }
    }

    /** An in-memory snapshot store. */
    private class MemorySnapshotStore : ContextSnapshotStore {
        private val saved = HashMap<SimSlot, ContextSnapshot>()

        override suspend fun load(sim: SimSlot): ContextSnapshot? = saved[sim]

        override suspend fun save(snapshot: ContextSnapshot) {
            saved[snapshot.record.sim] = snapshot
        }
    }

    private companion object {
        const val LONG_DISCONNECTION = "long_disconnection"
        const val SECOND_NS = 1_000_000_000L
        const val MINUTE_NS = 60 * SECOND_NS
        const val HOUR_NS = 60 * MINUTE_NS

        /** One hour after boot, so the boot attach window is long over. */
        const val T0 = HOUR_NS
        const val WALL_0 = 1_791_158_400_000L

        val SIM_0 = SimSlot(0)
        val SIM_1 = SimSlot(1)
        val HOME = Plmn("001", "01")
        val FOREIGN = Plmn("002", "01")
        val AIRPLANE_OFF = RadioPowerChanged(airplane_mode = false, radio_on = true)

        fun event(atNs: Long, sim: SimSlot = SIM_0): NormalizedEvent = NormalizedEvent(
            seq = atNs / SECOND_NS,
            ts_elapsed_ns = atNs,
            sim = sim.index,
            source = Source.SOURCE_FW,
            confidence = Confidence.CONFIDENCE_HIGH,
            backend = "aosp",
        )

        fun registration(
            atNs: Long,
            state: RegistrationState.State,
            plmn: Plmn? = null,
            roaming: Boolean = false,
        ): NormalizedEvent = event(atNs).copy(
            registration_state = RegistrationState(
                state = state,
                plmn_mcc = plmn?.mcc.orEmpty(),
                plmn_mnc = plmn?.mnc.orEmpty(),
                roaming = roaming,
            ),
        )

        /** A synthetic 4G cell of test network 001-01, one per SIM. */
        fun lteCell(sim: SimSlot): CellKey = CellKey(
            net_type = NetType.NET_TYPE_LTE,
            mcc = "001",
            mnc = "01",
            tac_or_lac = 0x101,
            cell_id = 0x1000L + sim.index,
        )

        /** A duration of the file (`30s`, `2m`, `1h`) in seconds. */
        fun seconds(text: String): Long {
            val match = requireNotNull(Regex("^([0-9]+)([smh])$").matchEntire(text)) { "Not a duration: $text" }
            val amount = match.groupValues[1].toLong()
            return when (match.groupValues[2]) {
                "s" -> amount
                "m" -> amount * 60
                else -> amount * 3600
            }
        }
    }
}
