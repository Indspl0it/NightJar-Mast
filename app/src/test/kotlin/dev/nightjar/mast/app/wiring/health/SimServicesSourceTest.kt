package dev.nightjar.mast.app.wiring.health

import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.dal.api.plugin.SimSlot
import kotlinx.coroutines.test.runTest
import nightjar.contract.v1.ForwardingState
import nightjar.contract.v1.NormalizedEvent
import org.junit.Test

class SimServicesSourceTest {
    private val sim0 = SimSlot(0)
    private val sim1 = SimSlot(1)

    private fun answer(
        sim: Int,
        service: ForwardingState.Service,
        active: Boolean,
        result: ForwardingState.Result = ForwardingState.Result.RESULT_OK,
    ) = NormalizedEvent(
        sim = sim,
        forwarding_state = ForwardingState(service = service, active = active, result = result),
    )

    @Test
    fun forwardingIsUnknownUntilTheNetworkAnswersThenFollowsTheAnswers() {
        val fold = ForwardingFold()
        assertThat(fold.forwarding(0)).isNull()

        assertThat(fold.apply(answer(0, ForwardingState.Service.SERVICE_CFU, active = false))).isTrue()
        assertThat(fold.forwarding(0)).isFalse()
        assertThat(fold.forwarding(1)).isNull()

        fold.apply(answer(0, ForwardingState.Service.SERVICE_CFB, active = true))
        assertThat(fold.forwarding(0)).isTrue()
    }

    @Test
    fun aFailedAnswerOrAnotherServiceKeepsTheLastState() {
        val fold = ForwardingFold()
        fold.apply(answer(0, ForwardingState.Service.SERVICE_CFU, active = true))

        val failed = answer(0, ForwardingState.Service.SERVICE_CFU, false, ForwardingState.Result.RESULT_ERROR)
        assertThat(fold.apply(failed)).isFalse()
        assertThat(fold.apply(answer(0, ForwardingState.Service.SERVICE_CW, active = false))).isFalse()
        assertThat(fold.forwarding(0)).isTrue()

        fold.forget(0)
        assertThat(fold.forwarding(0)).isNull()
    }

    private class MemoryStore : KeyValueStore {
        private val map = HashMap<String, String>()

        override fun get(key: String): String? = map[key]

        override fun put(key: String, value: String) {
            map[key] = value
        }
    }

    @Test
    fun theVoicemailNumberIsChangedOnlyAfterABaselineAndForThirtyDays() {
        val watch = VoicemailWatch(MemoryStore())
        val day = 24L * 60L * 60L * 1000L

        assertThat(watch.observe(0, 5, null, 0L)).isNull()
        assertThat(watch.observe(0, 5, "aa", 0L)).isFalse()
        assertThat(watch.observe(0, 5, "aa", day)).isFalse()
        assertThat(watch.observe(0, 5, "bb", 2 * day)).isTrue()
        assertThat(watch.observe(0, 5, "bb", 20 * day)).isTrue()
        assertThat(watch.observe(0, 5, "bb", 33 * day)).isFalse()
    }

    @Test
    fun aNewSimInTheSameSlotStartsANewBaseline() {
        val watch = VoicemailWatch(MemoryStore())
        watch.observe(0, 5, "aa", 0L)

        assertThat(watch.observe(0, 6, "bb", 1_000L)).isFalse()
    }

    private fun source(
        commands: suspend (Long, Long) -> List<Set<SimSlot>>,
        voicemail: suspend (Int, Long) -> Boolean? = { _, _ -> null },
        forwarding: (Int) -> Boolean? = { null },
    ) = SimServicesSource(
        slots = { listOf(sim0, sim1, SimSlot.DEVICE) },
        forwarding = forwarding,
        simCommands = commands,
        voicemail = voicemail,
    )

    @Test
    fun aSimCommandOfTheLastMonthMarksOnlyThatSimsSimApps() = runTest {
        val list = source(commands = { _, _ -> listOf(setOf(sim1)) }).read(nowMs = 100_000_000_000L, modemLive = true)

        assertThat(list.map { it.sim }).containsExactly(sim0, sim1).inOrder()
        assertThat(list[0].simAppsChanged).isFalse()
        assertThat(list[1].simAppsChanged).isTrue()
    }

    @Test
    fun noChangeIsReportedOnlyWhenTheModemDataIsLive() = runTest {
        val src = source(commands = { _, _ -> emptyList() })

        assertThat(src.read(100_000_000_000L, modemLive = false).map { it.simAppsChanged }).containsExactly(null, null)
        assertThat(src.read(100_000_000_000L, modemLive = true).map { it.simAppsChanged }).containsExactly(false, false)
    }

    @Test
    fun aFailedIncidentReadOrVoicemailReadGivesNotKnownAndForwardingComesThrough() = runTest {
        val src = source(
            commands = { _, _ -> error("db") },
            voicemail = { _, _ -> error("telephony") },
            forwarding = { slot -> slot == 0 },
        )

        val list = src.read(100_000_000_000L, modemLive = true)

        assertThat(list.map { it.simAppsChanged }).containsExactly(null, null)
        assertThat(list.map { it.voicemailChanged }).containsExactly(null, null)
        assertThat(list.map { it.callForwarding }).containsExactly(true, false).inOrder()
    }
}
