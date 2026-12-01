package dev.nightjar.mast.context.gates

import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.context.state.ContextRecords
import dev.nightjar.mast.context.state.Ev
import dev.nightjar.mast.core.api.model.detection.Familiarity
import dev.nightjar.mast.core.api.model.detection.TwoGPresence
import dev.nightjar.mast.dal.api.model.Plmn
import dev.nightjar.mast.dal.api.plugin.SimSlot
import nightjar.contract.v1.EnforcementEvent
import nightjar.contract.v1.NetType
import nightjar.contract.v1.NetTypeChanged
import nightjar.contract.v1.NormalizedEvent
import nightjar.contract.v1.RegistrationState
import nightjar.contract.v1.SecurityState
import org.junit.Test

class ContextFunctionsTest {
    private val sim0 = SimSlot(0)
    private val records = ContextRecords(listOf(sim0, SimSlot(1)))
    private val histories = EventHistories(records.slots)
    private val clock = TestClock()
    private val source = ContextAnalyzerSource(records, histories, clock)

    private fun feed(event: NormalizedEvent) {
        records.apply(event)
        source.observe(event)
    }

    private fun at(nowNs: Long): ContextFunctions {
        clock.elapsed = nowNs
        return source.functions(null, sim0)
    }

    @Test
    fun `home network and roaming read the record and are null when unknown`() {
        assertThat(at(T).homeNetwork()).isNull()
        assertThat(at(T).roaming()).isNull()
        records.setHomePlmn(sim0, Plmn("001", "01"))
        feed(Ev.registration(T, RegistrationState.State.STATE_REGISTERED_HOME))
        assertThat(at(T + S).homeNetwork()).isTrue()
        assertThat(at(T + S).roaming()).isFalse()
        feed(Ev.registration(T + 2 * S, RegistrationState.State.STATE_REGISTERED_ROAMING, mnc = "02", roaming = true))
        assertThat(at(T + 3 * S).homeNetwork()).isFalse()
        assertThat(at(T + 3 * S).roaming()).isTrue()
    }

    @Test
    fun `recent long disconnect follows the window in minutes`() {
        assertThat(at(T).recentLongDisconnect(10)).isNull()
        feed(Ev.registration(T, RegistrationState.State.STATE_REGISTERED_HOME))
        assertThat(at(T + S).recentLongDisconnect(10)).isFalse()
        feed(Ev.registration(T + M, RegistrationState.State.STATE_SEARCHING))
        feed(Ev.registration(T + 31 * M, RegistrationState.State.STATE_REGISTERED_HOME))
        assertThat(at(T + 33 * M).recentLongDisconnect(5)).isTrue()
        assertThat(at(T + 33 * M).recentLongDisconnect(1)).isFalse()
        assertThat(at(T + 33 * M).recentLongDisconnect(0)).isNull()
        assertThat(at(T + 33 * M).recentLongDisconnect(GateTiming.MAX_FUNCTION_MINUTES + 1)).isNull()
    }

    @Test
    fun `a disconnection shorter than 30 minutes is not a long one`() {
        feed(Ev.registration(T, RegistrationState.State.STATE_REGISTERED_HOME))
        feed(Ev.registration(T + M, RegistrationState.State.STATE_SEARCHING))
        feed(Ev.registration(T + 30 * M - S, RegistrationState.State.STATE_REGISTERED_HOME))
        assertThat(at(T + 31 * M).recentLongDisconnect(10)).isFalse()
    }

    @Test
    fun `two g normal here and familiar area are false when unknown`() {
        assertThat(at(T).twoGNormalHere()).isFalse()
        assertThat(at(T).familiarArea()).isFalse()
        records.setTwoGPresence(sim0, TwoGPresence.TWO_G_NORMAL_HERE, T)
        records.setFamiliarity(sim0, Familiarity(cellDaysSeen = 3, familiarArea = true, familiarWifiInRange = false), T)
        assertThat(at(T + M).twoGNormalHere()).isTrue()
        assertThat(at(T + M).familiarArea()).isTrue()
        records.setTwoGPresence(sim0, TwoGPresence.NOT_LEARNED, T)
        assertThat(at(T + M).twoGNormalHere()).isFalse()
    }

    @Test
    fun `attach window follows the last attach`() {
        assertThat(at(T).attachWindow()).isFalse()
        assertThat(at(GateTiming.MINUTE_NS).attachWindow()).isTrue()
        feed(Ev.radio(T, airplane = false, on = true))
        assertThat(at(T + M).attachWindow()).isTrue()
        assertThat(at(T + 3 * M).attachWindow()).isFalse()
    }

    @Test
    fun `security state reads the record`() {
        assertThat(at(T).securityState()).isNull()
        feed(Ev.authRequest(T))
        assertThat(at(T + S).securityState()).isEqualTo(SecurityState.SECURITY_STATE_AUTH_IN_PROGRESS)
    }

    @Test
    fun `self induced network type change covers user and NightJar changes`() {
        assertThat(at(T).selfInducedNetTypeChange(60)).isNull()
        feed(Ev.netType(T, NetType.NET_TYPE_LTE, NetType.NET_TYPE_NR_SA, NetTypeChanged.Reason.REASON_USER_POLICY))
        assertThat(at(T + 30 * S).selfInducedNetTypeChange(60)).isTrue()
        assertThat(at(T + 90 * S).selfInducedNetTypeChange(60)).isFalse()
        assertThat(at(T + 90 * S).selfInducedNetTypeChange(-1)).isNull()
    }

    @Test
    fun `seen and count use the event history and leave out the checked event`() {
        val own = Ev.enforcement(T, "block_2g", EnforcementEvent.Phase.PHASE_APPLIED)
        assertThat(at(T).seen("EnforcementEvent", 60 * S)).isFalse()
        assertThat(at(T).count("EnforcementEvent", 60 * S)).isEqualTo(0L)
        feed(own)
        assertThat(source.functions(own, sim0).seen("EnforcementEvent", 60 * S)).isFalse()
        val later = Ev.cell(T + 10 * S)
        feed(later)
        val functions = source.functions(later, sim0)
        assertThat(functions.nowNs).isEqualTo(T + 10 * S)
        assertThat(functions.seen("EnforcementEvent", 60 * S)).isTrue()
        assertThat(functions.count("EnforcementEvent", 60 * S)).isEqualTo(1L)
        assertThat(functions.seen("NoSuchEvent", 60 * S)).isNull()
    }

    @Test
    fun `a lost history reads unknown after a restart`() {
        clock.elapsed = T
        source.markHistoryLost()
        assertThat(at(T + 10 * S).seen("EnforcementEvent", 60 * S)).isNull()
        assertThat(at(T + 70 * S).seen("EnforcementEvent", 60 * S)).isFalse()
    }

    @Test
    fun `the device slot knows nothing about a SIM`() {
        val device = source.functions(null, SimSlot.DEVICE)
        assertThat(device.homeNetwork()).isNull()
        assertThat(device.seen("EnforcementEvent", 60 * S)).isNull()
        assertThat(source.simContext(SimSlot.DEVICE)).isNull()
        assertThat(source.simContext(sim0)).isNotNull()
    }
}
