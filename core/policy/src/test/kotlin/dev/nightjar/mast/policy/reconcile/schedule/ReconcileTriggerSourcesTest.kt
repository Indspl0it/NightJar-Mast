package dev.nightjar.mast.policy.reconcile.schedule

import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.core.api.fakes.plugin.FakeEventBus
import dev.nightjar.mast.dal.api.plugin.SimSlot
import dev.nightjar.mast.policy.merge.PolicyStateRepository
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.time.Duration.Companion.hours
import nightjar.contract.v1.GenericEvent
import nightjar.contract.v1.ModemBuildInfo
import nightjar.contract.v1.ModemCrash
import nightjar.contract.v1.NormalizedEvent
import nightjar.contract.v1.RadioPowerChanged
import nightjar.contract.v1.RegistrationState
import nightjar.contract.v1.SimChanged
import org.junit.Test
import java.io.IOException

@OptIn(ExperimentalCoroutinesApi::class)
class ReconcileTriggerSourcesTest {

    private fun simChanged(sim: Int, change: SimChanged.Change = SimChanged.Change.CHANGE_ICCID_CHANGED) =
        NormalizedEvent(sim = sim, sim_changed = SimChanged(change = change))

    private fun crash(from: ModemCrash.ModemState, to: ModemCrash.ModemState) =
        NormalizedEvent(sim = -1, modem_crash = ModemCrash(subsystem = "mss", from_state = from, to_state = to))

    private fun generic(type: String, sim: Int) = NormalizedEvent(sim = sim, generic_event = GenericEvent(type = type))

    private fun buildInfo(id: String) = NormalizedEvent(sim = -1, modem_build_info = ModemBuildInfo(ext_build_id = id))

    /** Collects [flow] in the background and returns the list that fills up. */
    private fun TestScope.collect(flow: Flow<ReconcileTrigger>): MutableList<ReconcileTrigger> {
        val out = mutableListOf<ReconcileTrigger>()
        backgroundScope.launch { flow.collect { out += it } }
        runCurrent()
        return out
    }

    @Test
    fun `boot asks for one pass of every SIM`() = runTest {
        assertThat(BootTriggerSource().triggers().toList()).containsExactly(ReconcileTrigger(TriggerCause.BOOT))
    }

    @Test
    fun `bus events map to SIM, modem restart and desired-state requests`() {
        val running = ModemCrash.ModemState.MODEM_STATE_RUNNING
        val crashed = ModemCrash.ModemState.MODEM_STATE_CRASHED
        val offline = ModemCrash.ModemState.MODEM_STATE_OFFLINE
        val desired = PolicyStateRepository.EVENT_TYPE
        val cases = listOf(
            simChanged(1) to ReconcileTrigger(TriggerCause.SIM_CHANGED, SimSlot(1)),
            simChanged(-1) to ReconcileTrigger(TriggerCause.SIM_CHANGED, null),
            simChanged(0, SimChanged.Change.CHANGE_UNSPECIFIED) to
                ReconcileTrigger(TriggerCause.SIM_CHANGED, SimSlot(0)),
            crash(crashed, running) to ReconcileTrigger(TriggerCause.MODEM_RESTART, null),
            crash(offline, running) to ReconcileTrigger(TriggerCause.MODEM_RESTART, null),
            crash(running, crashed) to null,
            crash(running, running) to null,
            generic(desired, 0) to ReconcileTrigger(TriggerCause.DESIRED_STATE_CHANGED, SimSlot(0)),
            generic(desired, -1) to ReconcileTrigger(TriggerCause.DESIRED_STATE_CHANGED, SimSlot.DEVICE),
            generic(desired, -7) to ReconcileTrigger(TriggerCause.DESIRED_STATE_CHANGED, null),
            generic("something_else", 0) to null,
            NormalizedEvent(sim = 0) to null,
        )
        for ((event, expected) in cases) {
            assertThat(BusTriggerSource.triggerOf(event)).isEqualTo(expected)
        }
    }

    @Test
    fun `a radio that comes on again asks for a pass of every SIM`() {
        fun power(radioOn: Boolean, airplane: Boolean) =
            NormalizedEvent(sim = -1, radio_power_changed = RadioPowerChanged(airplane_mode = airplane, radio_on = radioOn))

        assertThat(BusTriggerSource.triggerOf(power(radioOn = true, airplane = false)))
            .isEqualTo(ReconcileTrigger(TriggerCause.RADIO_ON, null))
        assertThat(BusTriggerSource.triggerOf(power(radioOn = false, airplane = false))).isNull()
        assertThat(BusTriggerSource.triggerOf(power(radioOn = false, airplane = true))).isNull()
        assertThat(BusTriggerSource.triggerOf(power(radioOn = true, airplane = true))).isNull()
    }

    @Test
    fun `the bus source reads the bus`() = runTest {
        val bus = FakeEventBus()
        val out = collect(BusTriggerSource(bus).triggers())
        bus.subscriptionCount.first { it > 0 }
        bus.publish(listOf(simChanged(0), generic("other", 0), simChanged(1)))
        runCurrent()
        assertThat(out).containsExactly(
            ReconcileTrigger(TriggerCause.SIM_CHANGED, SimSlot(0)),
            ReconcileTrigger(TriggerCause.SIM_CHANGED, SimSlot(1)),
        ).inOrder()
    }

    private fun registration(sim: Int, state: RegistrationState.State, present: Boolean = true) =
        NormalizedEvent(sim = sim, registration_state = RegistrationState(state = state, sim_present = present))

    @Test
    fun `a SIM registered again after a modem restart asks for a phone ready pass of that SIM`() {
        val home = RegistrationState.State.STATE_REGISTERED_HOME
        val roaming = RegistrationState.State.STATE_REGISTERED_ROAMING
        val noService = RegistrationState.State.STATE_NO_SERVICE
        val running = ModemCrash.ModemState.MODEM_STATE_RUNNING
        val offline = ModemCrash.ModemState.MODEM_STATE_OFFLINE
        val tracker = PhoneReadyTracker()

        // The first state after the start gives nothing: the boot pass covers it.
        assertThat(tracker.onEvent(registration(0, home))).isNull()
        assertThat(tracker.onEvent(registration(1, home))).isNull()
        // The modem restarts. The phone tracker of SIM 0 starts over with a registered state and
        // never sends a state without service; SIM 1 sends one.
        assertThat(tracker.onEvent(crash(offline, running))).isNull()
        assertThat(tracker.onEvent(registration(1, noService))).isNull()
        assertThat(tracker.onEvent(registration(0, home))).isEqualTo(ReconcileTrigger(TriggerCause.PHONE_READY, SimSlot(0)))
        assertThat(tracker.onEvent(registration(1, roaming))).isEqualTo(ReconcileTrigger(TriggerCause.PHONE_READY, SimSlot(1)))
        // A second registered state (a new network type) is no new readiness.
        assertThat(tracker.onEvent(registration(0, home))).isNull()
        // A slot that sent nothing before the restart counts as not ready after it.
        assertThat(tracker.onEvent(registration(2, home))).isEqualTo(ReconcileTrigger(TriggerCause.PHONE_READY, SimSlot(2)))
    }

    @Test
    fun `service lost and found, a SIM change and a radio power cycle each ask for one phone ready pass`() {
        val home = RegistrationState.State.STATE_REGISTERED_HOME
        val searching = RegistrationState.State.STATE_SEARCHING
        val connected = RegistrationState.State.STATE_CONNECTED
        val tracker = PhoneReadyTracker()
        val ready0 = ReconcileTrigger(TriggerCause.PHONE_READY, SimSlot(0))
        assertThat(tracker.onEvent(registration(0, home))).isNull()

        assertThat(tracker.onEvent(registration(0, searching))).isNull()
        // A connection state changes nothing.
        assertThat(tracker.onEvent(registration(0, connected))).isNull()
        assertThat(tracker.onEvent(registration(0, home))).isEqualTo(ready0)

        assertThat(tracker.onEvent(simChanged(0))).isNull()
        assertThat(tracker.onEvent(registration(0, home))).isEqualTo(ready0)

        assertThat(tracker.onEvent(registration(0, home, present = false))).isNull()
        assertThat(tracker.onEvent(registration(0, home))).isEqualTo(ready0)

        val off = NormalizedEvent(sim = -1, radio_power_changed = RadioPowerChanged(airplane_mode = true, radio_on = false))
        assertThat(tracker.onEvent(off)).isNull()
        assertThat(tracker.onEvent(registration(0, home))).isEqualTo(ready0)
        assertThat(tracker.onEvent(registration(0, home))).isNull()
    }

    @Test
    fun `the bus source sends the phone ready pass after the modem restart pass`() = runTest {
        val bus = FakeEventBus()
        val out = collect(BusTriggerSource(bus).triggers())
        bus.subscriptionCount.first { it > 0 }
        val home = RegistrationState.State.STATE_REGISTERED_HOME
        bus.publish(
            listOf(
                registration(0, home),
                crash(ModemCrash.ModemState.MODEM_STATE_OFFLINE, ModemCrash.ModemState.MODEM_STATE_RUNNING),
                registration(0, home),
            ),
        )
        runCurrent()
        assertThat(out).containsExactly(
            ReconcileTrigger(TriggerCause.MODEM_RESTART),
            ReconcileTrigger(TriggerCause.PHONE_READY, SimSlot(0)),
        ).inOrder()
    }

    private class MemoryMarkers(var stored: BuildMarker? = null, var failSave: Boolean = false) : BuildMarkerStore {
        override suspend fun load(): BuildMarker? = stored

        override suspend fun save(marker: BuildMarker) {
            if (failSave) throw IOException("disk full")
            stored = marker
        }
    }

    @Test
    fun `the first start only stores the builds`() = runTest {
        val bus = FakeEventBus()
        val markers = MemoryMarkers()
        val out = collect(OtaTriggerSource({ "phone/build/1" }, markers, bus).triggers())
        bus.subscriptionCount.first { it > 0 }
        bus.publish(listOf(buildInfo("MPSS.TEST.1")))
        runCurrent()
        assertThat(out).isEmpty()
        assertThat(markers.stored).isEqualTo(BuildMarker("phone/build/1", "MPSS.TEST.1"))
    }

    @Test
    fun `a new phone build asks for a pass at the start`() = runTest {
        val markers = MemoryMarkers(BuildMarker("phone/build/1", "MPSS.TEST.1"))
        val out = collect(OtaTriggerSource({ "phone/build/2" }, markers, FakeEventBus()).triggers())
        assertThat(out).containsExactly(ReconcileTrigger(TriggerCause.OTA))
        assertThat(markers.stored).isEqualTo(BuildMarker("phone/build/2", "MPSS.TEST.1"))
    }

    @Test
    fun `a new modem build asks for a pass and the same build does not`() = runTest {
        val bus = FakeEventBus()
        val markers = MemoryMarkers(BuildMarker("phone/build/1", "MPSS.TEST.1"))
        val out = collect(OtaTriggerSource({ "phone/build/1" }, markers, bus).triggers())
        bus.subscriptionCount.first { it > 0 }
        bus.publish(listOf(buildInfo("MPSS.TEST.1"), buildInfo(" "), buildInfo("x".repeat(257))))
        runCurrent()
        assertThat(out).isEmpty()
        bus.publish(listOf(buildInfo(" MPSS.TEST.2 "), buildInfo("MPSS.TEST.2")))
        runCurrent()
        assertThat(out).containsExactly(ReconcileTrigger(TriggerCause.OTA))
        assertThat(markers.stored?.extBuildId).isEqualTo("MPSS.TEST.2")
    }

    @Test
    fun `an unreadable fingerprint and a failed store still work`() = runTest {
        val markers = MemoryMarkers(BuildMarker("phone/build/1", null), failSave = true)
        val unreadable = collect(OtaTriggerSource({ null }, markers, FakeEventBus()).triggers())
        assertThat(unreadable).isEmpty()
        val changed = collect(OtaTriggerSource({ "phone/build/2" }, markers, FakeEventBus()).triggers())
        assertThat(changed).containsExactly(ReconcileTrigger(TriggerCause.OTA))
        assertThat(markers.stored).isEqualTo(BuildMarker("phone/build/1", null))
    }

    @Test
    fun `the hub feeds every source to the scheduler and survives a failed source`() = runTest {
        val passes = mutableListOf<Pair<SimSlot, Set<TriggerCause>>>()
        val scheduler = ReconcileScheduler(backgroundScope, { listOf(SimSlot(0)) }) { sim, causes ->
            passes += sim to causes
        }
        val broken = object : ReconcileTriggerSource {
            override val name: String = "broken"
            override fun triggers(): Flow<ReconcileTrigger> = flow { error("source failed on purpose") }
        }
        val hub = ReconcileTriggerHub(setOf(broken, BootTriggerSource()))
        hub.start(backgroundScope, scheduler)
        advanceTimeBy(24.hours)
        runCurrent()
        // Only the boot pass runs: no timer asks for more.
        assertThat(passes).containsExactly(SimSlot(0) to setOf(TriggerCause.BOOT))
    }
}
