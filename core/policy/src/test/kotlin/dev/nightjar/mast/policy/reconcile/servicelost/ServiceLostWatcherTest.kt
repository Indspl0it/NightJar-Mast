package dev.nightjar.mast.policy.reconcile.servicelost

import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.core.api.fakes.plugin.FakeEventBus
import dev.nightjar.mast.dal.api.plugin.SimSlot
import dev.nightjar.mast.policy.reconcile.diff.DriftSnapshot
import dev.nightjar.mast.policy.reconcile.diff.DriftStateStore
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import nightjar.contract.v1.Confidence
import nightjar.contract.v1.EnforcementEvent
import nightjar.contract.v1.NormalizedEvent
import nightjar.contract.v1.RegistrationState
import nightjar.contract.v1.Source
import org.junit.Test

// Synthetic test data only: no identities.

@OptIn(ExperimentalCoroutinesApi::class)
class ServiceLostWatcherTest {
    private class FakeNotices : ServiceLostNotices {
        val shown = mutableListOf<SimSlot>()
        val features = mutableListOf<String>()
        val failed = mutableListOf<SimSlot>()
        val cleared = mutableListOf<SimSlot>()

        override fun show(sim: SimSlot, featureId: String) {
            shown += sim
            features += featureId
        }

        override fun putBackFailed(sim: SimSlot) {
            failed += sim
        }

        override fun clear(sim: SimSlot) {
            cleared += sim
        }
    }

    private class Rig(
        scope: TestScope,
        lookbackNs: Long = ServiceLostWatcher.LOOKBACK_NS,
        ignoresChange: (String, Int) -> Boolean = { _, _ -> false },
    ) {
        val bus = FakeEventBus(capacity = 256)
        val notices = FakeNotices()
        private var seq = 0L
        private var nowNs = 0L

        init {
            ServiceLostWatcher(bus, notices, lookbackNs, ignoresChange)
                .start(scope.backgroundScope)
            scope.runCurrent()
        }

        fun advanceSeconds(seconds: Long) {
            nowNs += seconds * NS_PER_SECOND
        }

        private fun event(sim: Int) = NormalizedEvent(
            seq = ++seq,
            ts_elapsed_ns = nowNs,
            sim = sim,
            source = Source.SOURCE_APP,
            confidence = Confidence.CONFIDENCE_HIGH,
            backend = "test",
            ts_wall_ms = WALL_MS,
            schema_minor = 1,
        )

        suspend fun registration(sim: Int, state: RegistrationState.State, simPresent: Boolean = true) {
            bus.publish(
                listOf(
                    event(sim).copy(
                        registration_state = RegistrationState(state = state, sim_present = simPresent),
                    ),
                ),
            )
        }

        /** The device-wide copy of a radio change of [sim], as the runtime publishes it. */
        suspend fun radioChange(
            sim: Int,
            target: String = "fast_reregister/sim$sim",
            phase: EnforcementEvent.Phase = EnforcementEvent.Phase.PHASE_APPLIED,
            feature: String = "fast_reregister",
        ) {
            bus.publish(
                listOf(
                    event(-1).copy(
                        enforcement_event = EnforcementEvent(
                            feature_id = feature,
                            action_id = feature,
                            txn_id = 5,
                            phase = phase,
                            target = target,
                        ),
                    ),
                ),
            )
        }
    }

    @Test
    fun `a SIM that loses service after a radio change gets the notice at once`() = runTest {
        val rig = Rig(this)
        rig.radioChange(0)
        rig.advanceSeconds(3)
        rig.registration(0, RegistrationState.State.STATE_NO_SERVICE)
        runCurrent()

        assertThat(rig.notices.shown).containsExactly(SimSlot(0))
        // The notice names the change that came before the loss.
        assertThat(rig.notices.features).containsExactly("fast_reregister")
    }

    @Test
    fun `a change that the app names as its own is not the cause of a loss`() = runTest {
        val ignored = mutableListOf<Pair<String, Int>>()
        val rig = Rig(this, ignoresChange = { feature, sim ->
            ignored += feature to sim
            feature == "avoid_suspect_cell"
        })
        rig.radioChange(1, feature = "avoid_suspect_cell", target = "avoid_suspect_cell/sim1")
        rig.advanceSeconds(3)
        rig.registration(1, RegistrationState.State.STATE_SEARCHING)
        rig.registration(1, RegistrationState.State.STATE_NO_SERVICE)
        runCurrent()

        assertThat(rig.notices.shown).isEmpty()
        assertThat(ignored).containsExactly("avoid_suspect_cell" to 1)
    }

    @Test
    fun `an ignored change leaves the notice of an earlier change as it is, and other changes still count`() = runTest {
        val rig = Rig(this, ignoresChange = { feature, _ -> feature == "avoid_suspect_cell" })
        rig.radioChange(0)
        rig.advanceSeconds(1)
        rig.radioChange(0, feature = "avoid_suspect_cell", target = "avoid_suspect_cell/sim0")
        rig.advanceSeconds(2)
        rig.registration(0, RegistrationState.State.STATE_NO_SERVICE)
        runCurrent()

        // The earlier change of another feature stays the cause. The ignored change did not replace it.
        assertThat(rig.notices.features).containsExactly("fast_reregister")
    }

    @Test
    fun `nothing runs without an event`() = runTest {
        val rig = Rig(this)
        rig.radioChange(0)
        rig.registration(0, RegistrationState.State.STATE_SEARCHING)
        runCurrent()
        val shown = rig.notices.shown.size

        advanceTimeBy(10 * 60 * 1_000L)
        runCurrent()

        assertThat(rig.notices.shown).hasSize(shown)
        assertThat(rig.notices.cleared).isEmpty()
    }

    @Test
    fun `the notice shows once for one loss`() = runTest {
        val rig = Rig(this)
        rig.radioChange(0)
        rig.registration(0, RegistrationState.State.STATE_SEARCHING)
        rig.registration(0, RegistrationState.State.STATE_NO_SERVICE)
        runCurrent()

        assertThat(rig.notices.shown).hasSize(1)
    }

    @Test
    fun `the notice goes away when the SIM has service again`() = runTest {
        val rig = Rig(this)
        rig.radioChange(0)
        rig.registration(0, RegistrationState.State.STATE_NO_SERVICE)
        rig.registration(0, RegistrationState.State.STATE_REGISTERED_HOME)
        runCurrent()

        assertThat(rig.notices.cleared).containsExactly(SimSlot(0))
    }

    @Test
    fun `the notice goes away when the SIM card is removed`() = runTest {
        val rig = Rig(this)
        rig.radioChange(0)
        rig.registration(0, RegistrationState.State.STATE_NO_SERVICE)
        rig.registration(0, RegistrationState.State.STATE_NO_SERVICE, simPresent = false)
        runCurrent()

        assertThat(rig.notices.cleared).containsExactly(SimSlot(0))
    }

    @Test
    fun `a service loss with no NightJar radio change gets no notice`() = runTest {
        val rig = Rig(this)
        rig.registration(0, RegistrationState.State.STATE_NO_SERVICE)
        runCurrent()

        assertThat(rig.notices.shown).isEmpty()
    }

    @Test
    fun `a loss long after the radio change gets no notice`() = runTest {
        val rig = Rig(this)
        rig.radioChange(0)
        rig.advanceSeconds(121)
        rig.registration(0, RegistrationState.State.STATE_NO_SERVICE)
        runCurrent()

        assertThat(rig.notices.shown).isEmpty()
    }

    @Test
    fun `a radio change that comes while the SIM is already out of service gets no notice`() = runTest {
        val rig = Rig(this)
        rig.registration(1, RegistrationState.State.STATE_SEARCHING)
        rig.advanceSeconds(5)
        rig.radioChange(1)
        runCurrent()

        assertThat(rig.notices.shown).isEmpty()
    }

    @Test
    fun `a change that was refused, aborted or failed is not the cause of a loss`() = runTest {
        val rig = Rig(this)
        for (phase in listOf(
            EnforcementEvent.Phase.PHASE_BEGIN,
            EnforcementEvent.Phase.PHASE_ABORTED,
            EnforcementEvent.Phase.PHASE_FAILED,
        )) {
            rig.radioChange(0, phase = phase)
        }
        rig.advanceSeconds(3)
        rig.registration(0, RegistrationState.State.STATE_NO_SERVICE)
        runCurrent()

        assertThat(rig.notices.shown).isEmpty()
    }

    @Test
    fun `a loss that started before the change is not blamed on it`() = runTest {
        val rig = Rig(this)
        rig.registration(0, RegistrationState.State.STATE_NO_SERVICE)
        rig.advanceSeconds(10)
        rig.registration(0, RegistrationState.State.STATE_REGISTERED_HOME)
        rig.advanceSeconds(10)
        rig.radioChange(0)
        rig.advanceSeconds(10)
        rig.registration(0, RegistrationState.State.STATE_REGISTERED_HOME)
        runCurrent()

        assertThat(rig.notices.shown).isEmpty()
    }

    @Test
    fun `the radio change of one SIM does not start the notice of the other`() = runTest {
        val rig = Rig(this)
        rig.radioChange(0)
        rig.registration(1, RegistrationState.State.STATE_NO_SERVICE)
        runCurrent()

        assertThat(rig.notices.shown).isEmpty()
    }

    @Test
    fun `a real device-wide change names no SIM and starts nothing`() = runTest {
        val rig = Rig(this)
        rig.radioChange(0, target = "fast_reregister/sim-1")
        rig.registration(0, RegistrationState.State.STATE_NO_SERVICE)
        runCurrent()

        assertThat(rig.notices.shown).isEmpty()
    }

    @Test
    fun `the SIM of a target text is read from its end`() {
        assertThat(ServiceLostWatcher.simOfTarget("block_2g/sim1")).isEqualTo(1)
        assertThat(ServiceLostWatcher.simOfTarget("block_2g")).isNull()
        assertThat(ServiceLostWatcher.simOfTarget("block_2g/simx")).isNull()
    }

    private companion object {
        const val NS_PER_SECOND = 1_000_000_000L
        const val WALL_MS = 1_700_000_000_000L
    }
}
