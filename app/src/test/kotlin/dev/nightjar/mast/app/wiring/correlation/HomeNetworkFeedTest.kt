package dev.nightjar.mast.app.wiring.correlation

import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.app.wiring.resume.ResumeSignal
import dev.nightjar.mast.context.state.ContextRecords
import dev.nightjar.mast.dal.api.model.EfReadResult
import dev.nightjar.mast.dal.api.model.ElementaryFile
import dev.nightjar.mast.dal.api.model.EsimProfile
import dev.nightjar.mast.dal.api.model.Plmn
import dev.nightjar.mast.dal.api.model.SimInfo
import dev.nightjar.mast.dal.api.plugin.PluginMeta
import dev.nightjar.mast.dal.api.plugin.SimSlot
import dev.nightjar.mast.dal.api.provider.SimProvider
import dev.nightjar.mast.detection.analyzers.second_sim_witness.SecondSimWitness
import dev.nightjar.mast.detection.analyzers.second_sim_witness.WitnessMatch
import dev.nightjar.mast.detection.analyzers.second_sim_witness.WitnessOutcome
import dev.nightjar.mast.detection.analyzers.second_sim_witness.WitnessRule
import dev.nightjar.mast.detection.analyzers.second_sim_witness.WitnessRules
import dev.nightjar.mast.detection.analyzers.second_sim_witness.WitnessStrings
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import nightjar.contract.v1.CarrierPrivilegeObserved
import nightjar.contract.v1.NetType
import nightjar.contract.v1.NormalizedEvent
import nightjar.contract.v1.RegistrationState
import nightjar.contract.v1.SuciProvisioning
import org.junit.Test
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean

/** The home network feed. Synthetic networks 001-01 and 001-02 only. */
@OptIn(ExperimentalCoroutinesApi::class)
class HomeNetworkFeedTest {
    private val sim0 = SimSlot(0)
    private val sim1 = SimSlot(1)
    private val homeA = Plmn("001", "01")
    private val homeB = Plmn("001", "02")
    private val second = 1_000_000_000L

    private class StubSimProvider : SimProvider {
        override val meta: PluginMeta = PluginMeta(
            id = "stub_sim",
            version = 1,
            apiLevels = 1..1,
            requires = emptySet(),
            provides = emptySet(),
        )
        private val mutableSlots = MutableStateFlow<List<SimInfo>>(emptyList())
        val homes = ConcurrentHashMap<Int, Plmn>()
        val failRead = AtomicBoolean(false)

        override val slots: StateFlow<List<SimInfo>> = mutableSlots

        /** Replaces the slot list so the slot flow emits. [present] lists the slot indexes with a SIM. */
        fun setPresent(vararg present: Int) {
            mutableSlots.value = present.map { SimInfo(SimSlot(it), present = true, iccidHash = null, imsiHash = null, esim = false) }
        }

        override suspend fun readEf(sim: SimSlot, ef: ElementaryFile): EfReadResult = EfReadResult.Unsupported

        override suspend fun homePlmn(sim: SimSlot): Plmn? {
            if (failRead.get()) throw IllegalStateException("read failed")
            return homes[sim.index]
        }

        override suspend fun suciProvisioning(sim: SimSlot): SuciProvisioning? = null

        override suspend fun esimProfiles(): List<EsimProfile> = emptyList()

        override suspend fun carrierPrivilegedPackages(sim: SimSlot): List<CarrierPrivilegeObserved> = emptyList()
    }

    private class Rig(sims: StubSimProvider) {
        val records = ContextRecords(listOf(SimSlot(0), SimSlot(1)))
        val events = MutableSharedFlow<NormalizedEvent>(extraBufferCapacity = 16)
        val resume = ResumeSignal()
        val scope = TestScope(StandardTestDispatcher())
        val feed = HomeNetworkFeed(sims = { sims }, records = { records }, events = { events }, resume = resume)
    }

    private fun registration(sim: Int, atSeconds: Long, net: NetType, seq: Long = atSeconds) = NormalizedEvent(
        seq = seq,
        ts_elapsed_ns = atSeconds * second,
        sim = sim,
        registration_state = RegistrationState(state = RegistrationState.State.STATE_REGISTERED_HOME, net_type = net),
    )

    @Test
    fun `two SIMs on different operators each get their own home network`() {
        val sims = StubSimProvider()
        sims.homes[0] = homeA
        sims.homes[1] = homeB
        val rig = Rig(sims)

        assertThat(rig.feed.start(rig.scope)).isTrue()
        assertThat(rig.feed.start(rig.scope)).isFalse()
        sims.setPresent(0, 1)
        rig.scope.runCurrent()

        assertThat(rig.records.record(sim0)?.value?.homePlmn).isEqualTo(homeA)
        assertThat(rig.records.record(sim1)?.value?.homePlmn).isEqualTo(homeB)
        assertThat(rig.feed.failureCount).isEqualTo(0L)
        rig.scope.cancel()
    }

    @Test
    fun `a home network that appears after the slots read is picked up at the next registration event of that SIM`() {
        val sims = StubSimProvider()
        sims.homes[0] = homeA
        val rig = Rig(sims)
        rig.feed.start(rig.scope)
        sims.setPresent(0, 1)
        rig.scope.runCurrent()
        assertThat(rig.records.record(sim1)?.value?.homePlmn).isNull()

        // The slot list does not change, only the home network of SIM 1 becomes readable.
        sims.homes[1] = homeB
        rig.events.tryEmit(registration(sim = 1, atSeconds = 10, net = NetType.NET_TYPE_LTE))
        rig.scope.runCurrent()

        assertThat(rig.records.record(sim1)?.value?.homePlmn).isEqualTo(homeB)
        assertThat(rig.records.record(sim0)?.value?.homePlmn).isEqualTo(homeA)
        rig.scope.cancel()
    }

    @Test
    fun `a device wide event reads every slot`() {
        val sims = StubSimProvider()
        val rig = Rig(sims)
        rig.feed.start(rig.scope)
        rig.scope.runCurrent()
        sims.homes[0] = homeA
        sims.homes[1] = homeB

        rig.events.tryEmit(registration(sim = -1, atSeconds = 5, net = NetType.NET_TYPE_LTE))
        rig.scope.runCurrent()

        assertThat(rig.records.record(sim0)?.value?.homePlmn).isEqualTo(homeA)
        assertThat(rig.records.record(sim1)?.value?.homePlmn).isEqualTo(homeB)
        rig.scope.cancel()
    }

    @Test
    fun `an event for a slot that has no record changes nothing and does not throw`() {
        val sims = StubSimProvider()
        sims.homes[3] = homeA
        val rig = Rig(sims)
        rig.feed.start(rig.scope)
        rig.scope.runCurrent()

        rig.events.tryEmit(registration(sim = 3, atSeconds = 5, net = NetType.NET_TYPE_LTE))
        rig.scope.runCurrent()

        assertThat(rig.records.record(sim0)?.value?.homePlmn).isNull()
        assertThat(rig.records.record(sim1)?.value?.homePlmn).isNull()
        assertThat(rig.feed.failureCount).isEqualTo(0L)
        rig.scope.cancel()
    }

    @Test
    fun `a SIM that left the slot clears its home network`() {
        val sims = StubSimProvider()
        sims.homes[0] = homeA
        sims.homes[1] = homeB
        val rig = Rig(sims)
        rig.feed.start(rig.scope)
        sims.setPresent(0, 1)
        rig.scope.runCurrent()

        sims.homes.remove(1)
        sims.setPresent(0)
        rig.scope.runCurrent()

        assertThat(rig.records.record(sim0)?.value?.homePlmn).isEqualTo(homeA)
        assertThat(rig.records.record(sim1)?.value?.homePlmn).isNull()
        rig.scope.cancel()
    }

    @Test
    fun `a read that throws keeps the known value and is counted`() {
        val sims = StubSimProvider()
        sims.homes[0] = homeA
        val rig = Rig(sims)
        rig.feed.start(rig.scope)
        sims.setPresent(0)
        rig.scope.runCurrent()
        assertThat(rig.records.record(sim0)?.value?.homePlmn).isEqualTo(homeA)

        sims.failRead.set(true)
        rig.events.tryEmit(registration(sim = 0, atSeconds = 20, net = NetType.NET_TYPE_LTE))
        rig.scope.runCurrent()

        assertThat(rig.records.record(sim0)?.value?.homePlmn).isEqualTo(homeA)
        assertThat(rig.feed.failureCount).isAtLeast(1L)
        rig.scope.cancel()
    }

    @Test
    fun `an ended event source is collected again only at the next resume event, never by time`() {
        val sims = StubSimProvider()
        var collections = 0
        val records = ContextRecords(listOf(sim0, sim1))
        val resume = ResumeSignal()
        val scope = TestScope(StandardTestDispatcher())
        val feed = HomeNetworkFeed(
            sims = { sims },
            records = { records },
            events = {
                collections++
                kotlinx.coroutines.flow.emptyFlow()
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

    @Test
    fun `with the feed, two active SIMs on different operators give the witness a decision, not network unknown`() {
        val sims = StubSimProvider()
        sims.homes[0] = homeA
        sims.homes[1] = homeB
        val rig = Rig(sims)
        rig.feed.start(rig.scope)
        sims.setPresent(0, 1)
        rig.scope.runCurrent()

        val now = 200L * second
        // Both SIMs are registered. SIM 1 moved down to 3G at 100 s, SIM 0 reports a drop at 110 s.
        rig.records.apply(registration(sim = 0, atSeconds = 190, net = NetType.NET_TYPE_LTE, seq = 1))
        rig.records.apply(registration(sim = 1, atSeconds = 190, net = NetType.NET_TYPE_UMTS, seq = 2))
        val witness = SecondSimWitness(rules())
        witness.observe(registration(sim = 1, atSeconds = 100, net = NetType.NET_TYPE_LTE, seq = 3))
        witness.observe(registration(sim = 1, atSeconds = 105, net = NetType.NET_TYPE_UMTS, seq = 4))
        val query = SecondSimWitnessQuery(witness) { now }

        val answer = query.query(
            sim = sim0,
            reason = "dropped_to_2g",
            atElapsedNs = 110L * second,
            own = rig.records.record(sim0)?.value,
            other = rig.records.record(sim1)?.value,
        )

        assertThat(answer).isNotNull()
        assertThat(answer?.evidence?.get("result")).isEqualTo(WitnessOutcome.SAME.key)
        assertThat(answer?.fired).isTrue()
        rig.scope.cancel()
    }

    @Test
    fun `without a home network the same query stays unknown and never fires`() {
        val records = ContextRecords(listOf(sim0, sim1))
        records.apply(registration(sim = 0, atSeconds = 190, net = NetType.NET_TYPE_LTE, seq = 1))
        records.apply(registration(sim = 1, atSeconds = 190, net = NetType.NET_TYPE_UMTS, seq = 2))
        val witness = SecondSimWitness(rules())
        witness.observe(registration(sim = 1, atSeconds = 105, net = NetType.NET_TYPE_UMTS, seq = 3))
        val query = SecondSimWitnessQuery(witness) { 200L * second }

        val answer = query.query(sim0, "dropped_to_2g", 110L * second, records.record(sim0)?.value, records.record(sim1)?.value)

        assertThat(answer?.evidence?.get("result")).isEqualTo(WitnessOutcome.UNKNOWN.key)
        assertThat(answer?.evidence?.get("reason")).isEqualTo("network_unknown")
        assertThat(answer?.fired).isFalse()
    }

    private fun rules() = WitnessRules(
        rules = listOf(
            WitnessRule(
                id = "network_wide_service",
                signals = setOf("dropped_to_2g"),
                match = WitnessMatch.NET_TYPE_CHANGE_OR_SERVICE_LOSS,
                windowNs = 120L * second,
                lowers = true,
            ),
        ),
        strings = WitnessStrings(
            same = "second_sim_witness_same",
            different = "second_sim_witness_different",
            unknownSameNetwork = "second_sim_witness_unknown_same_network",
            notAvailable = "second_sim_witness_not_available",
        ),
    )
}
