package dev.nightjar.mast.app.wiring.correlation

import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.app.wiring.resume.ResumeSignal
import dev.nightjar.mast.context.state.ContextRecord
import dev.nightjar.mast.context.state.Stamped
import dev.nightjar.mast.dal.api.model.Plmn
import dev.nightjar.mast.dal.api.plugin.SimSlot
import dev.nightjar.mast.detection.analyzers.second_sim_witness.SecondSimWitness
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import nightjar.contract.v1.NetType
import nightjar.contract.v1.NormalizedEvent
import nightjar.contract.v1.RegistrationState
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class SecondSimWitnessWiringTest {
    private val sim0 = SimSlot(0)
    private val home = Plmn("001", "01")
    private val now = 10L * 60L * 1_000_000_000L

    @Test
    fun `a fresh registered state reads registered, with the home network`() {
        val record = ContextRecord(
            sim = sim0,
            homePlmn = home,
            registrationState = Stamped(RegistrationState.State.STATE_REGISTERED_ROAMING, now),
        )
        val view = SecondSimWitnessQuery.viewOf(sim0, record, now)
        assertThat(view.registered).isTrue()
        assertThat(view.homePlmn).isEqualTo(home)
    }

    @Test
    fun `no service reads not registered`() {
        val record = ContextRecord(sim = sim0, registrationState = Stamped(RegistrationState.State.STATE_NO_SERVICE, now))
        assertThat(SecondSimWitnessQuery.viewOf(sim0, record, now).registered).isFalse()
    }

    @Test
    fun `a stale or missing state is unknown, never registered`() {
        val stale = ContextRecord(sim = sim0, registrationState = Stamped(RegistrationState.State.STATE_REGISTERED_HOME, now, stale = true))
        assertThat(SecondSimWitnessQuery.viewOf(sim0, stale, now).registered).isNull()
        assertThat(SecondSimWitnessQuery.viewOf(sim0, null, now).registered).isNull()
        assertThat(SecondSimWitnessQuery.viewOf(sim0, null, now).homePlmn).isNull()
    }

    @Test
    fun `without loaded rules the query gives null, so the witness log decides`() {
        val query = SecondSimWitnessQuery(SecondSimWitness(rules = null)) { now }
        assertThat(query.query(sim0, "downgrade_to_2g", now, ContextRecord(sim0), ContextRecord(SimSlot(1)))).isNull()
    }

    @Test
    fun `the feed gives each event to the witness and counts a failing event`() {
        val witness = SecondSimWitness(rules = null)
        val scope = TestScope(StandardTestDispatcher())
        val good = NormalizedEvent(
            seq = 1,
            ts_elapsed_ns = now,
            sim = 0,
            registration_state = nightjar.contract.v1.RegistrationState(
                state = RegistrationState.State.STATE_NO_SERVICE,
                net_type = NetType.NET_TYPE_NONE,
            ),
        )
        val resume = ResumeSignal()
        val feed = SecondSimWitnessFeed(witness = { witness }, events = { flowOf(good) }, resume = resume)

        assertThat(feed.start(scope)).isTrue()
        assertThat(feed.start(scope)).isFalse()
        scope.runCurrent()

        assertThat(witness.observations().map { it.kind }).contains(SecondSimWitness.Kind.SERVICE_LOSS)
        // The flow ended once: counted. Time alone does not collect it again; an event does.
        assertThat(feed.failureCount).isEqualTo(1L)
        scope.advanceTimeBy(3_600_000L)
        assertThat(feed.failureCount).isEqualTo(1L)
        resume.fire()
        scope.runCurrent()
        assertThat(feed.failureCount).isEqualTo(2L)
        scope.cancel()
    }

    @Test
    fun `a failing bus flow is collected again at the next resume event`() {
        val scope = TestScope(StandardTestDispatcher())
        var collections = 0
        val resume = ResumeSignal()
        val feed = SecondSimWitnessFeed(
            witness = { SecondSimWitness(rules = null) },
            events = {
                flow<NormalizedEvent> {
                    collections++
                    error("bus failed")
                }
            },
            resume = resume,
        )
        feed.start(scope)
        scope.runCurrent()
        scope.advanceTimeBy(3_600_000L)
        assertThat(collections).isEqualTo(1)
        resume.fire()
        scope.runCurrent()
        assertThat(collections).isEqualTo(2)
        scope.cancel()
    }
}
