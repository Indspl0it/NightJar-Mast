package dev.nightjar.mast.alerts.state

import app.cash.turbine.test
import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.alerts.content.SimChip
import dev.nightjar.mast.alerts.decide.TestIncidents
import dev.nightjar.mast.alerts.decide.TestIncidents.SIM_1
import dev.nightjar.mast.alerts.decide.TestIncidents.SIM_2
import dev.nightjar.mast.core.api.model.detection.Incident
import dev.nightjar.mast.core.api.model.detection.UserVerdict
import dev.nightjar.mast.core.api.model.detection.Verdict
import dev.nightjar.mast.core.api.model.policy.ActiveLockdown
import dev.nightjar.mast.core.api.model.policy.Level
import dev.nightjar.mast.core.api.model.policy.PolicyState
import dev.nightjar.mast.core.api.read.MonitoringState
import dev.nightjar.mast.core.api.read.SimStatus
import dev.nightjar.mast.dal.api.capability.Tier
import dev.nightjar.mast.dal.api.plugin.SimSlot
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runTest
import nightjar.contract.v1.NetType
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class ProtectionStateAggregatorTest {

    private val now = TestIncidents.T0 + 30 * TestIncidents.MINUTE
    private val hour = 60 * TestIncidents.MINUTE

    private val incidents = MutableStateFlow<List<Incident>>(emptyList())
    private val policies = MutableStateFlow(
        listOf(PolicyState(SIM_1, Level.GUARD, updatedMs = 0), PolicyState(SIM_2, Level.WATCH, updatedMs = 0)),
    )
    private val sims = MutableStateFlow(
        listOf(
            SimStatus(SIM_2, netType = NetType.NET_TYPE_LTE, encrypted = true, inService = true),
            SimStatus(SIM_1, netType = NetType.NET_TYPE_NR_SA, encrypted = true, inService = true),
        ),
    )
    private val tier = MutableStateFlow<Tier?>(Tier.T1)
    private val monitoring = MutableStateFlow(true)
    private val health = MutableStateFlow(MonitoringState.LIVE)

    private val rechecks = MutableSharedFlow<Unit>(extraBufferCapacity = 4)

    private fun aggregator(clock: () -> Long = { now }) = ProtectionStateAggregator(
        openIncidents = incidents,
        policies = policies,
        sims = sims,
        tier = tier,
        monitoringOn = monitoring,
        health = health,
        nowMs = clock,
        rechecks = rechecks,
    )

    @Test
    fun anIncidentMarkedAsFalseAlarmDoesNotCountForTheWorstVerdict() {
        val open = TestIncidents.incident(verdict = Verdict.WORTH_A_LOOK)
        assertThat(ProtectionStateAggregator.worstVerdict(listOf(open), now)).isEqualTo(Verdict.WORTH_A_LOOK)
        val marked = open.copy(userVerdict = UserVerdict.FALSE_ALARM)
        assertThat(ProtectionStateAggregator.worstVerdict(listOf(marked), now)).isNull()
    }

    @Test
    fun allInputsGiveTheStateOnceTheyAreRead() = runTest {
        aggregator().state().test {
            val state = expectMostRecentItem()
            assertThat(state.verdict).isNull()
            assertThat(state.verdictKnown).isTrue()
            assertThat(state.shape).isEqualTo(VerdictShape.CIRCLE)
            assertThat(state.level).isEqualTo(Level.WATCH)
            assertThat(state.tier).isEqualTo(Tier.T1)
            assertThat(state.lockdown).isFalse()
            assertThat(state.monitoring).isTrue()
            assertThat(state.health).isEqualTo(MonitoringState.LIVE)
            assertThat(state.subtitle).isEqualTo(ProtectionSubtitle.LEVEL_AND_TIER)
            assertThat(state.sims.map { it.sim }).containsExactly(SIM_1, SIM_2).inOrder()
            assertThat(state.sims.map { it.chip }).containsExactly(SimChip.SIM_1, SimChip.SIM_2).inOrder()
            assertThat(state.sims.map { it.netType })
                .containsExactly(NetType.NET_TYPE_NR_SA, NetType.NET_TYPE_LTE)
                .inOrder()
            assertThat(state.sims.map { it.level }).containsExactly(Level.GUARD, Level.WATCH).inOrder()
            cancelAndIgnoreRemainingEvents()
        }
    }

    @Test
    fun aBurstOfChangesEndsInTheNewestState() = runTest {
        aggregator().state().test {
            expectMostRecentItem()
            monitoring.value = false
            health.value = MonitoringState.DEGRADED

            val state = expectMostRecentItem()
            assertThat(state.monitoring).isFalse()
            assertThat(state.health).isEqualTo(MonitoringState.DEGRADED)
            assertThat(state.subtitle).isEqualTo(ProtectionSubtitle.MONITORING_OFF)
            expectNoEvents()
            cancelAndIgnoreRemainingEvents()
        }
    }

    @Test
    fun theVerdictIsTheWorstOpenIncidentOfTheLast24Hours() = runTest {
        val old = TestIncidents.incident(id = 1, verdict = Verdict.LIKELY_ATTACK)
            .copy(endEpochMs = now - 25 * hour)
        val closed = TestIncidents.incident(id = 2, verdict = Verdict.LIKELY_ATTACK, open = false)
        val recent = TestIncidents.incident(id = 3, verdict = Verdict.WORTH_A_LOOK, sims = setOf(SIM_2))
        incidents.value = listOf(old, closed, recent)

        aggregator().state().test {
            val state = expectMostRecentItem()
            assertThat(state.verdict).isEqualTo(Verdict.WORTH_A_LOOK)
            assertThat(state.shape).isEqualTo(VerdictShape.TRIANGLE)
            assertThat(state.sims.first { it.sim == SIM_1 }.verdict).isNull()
            assertThat(state.sims.first { it.sim == SIM_2 }.verdict).isEqualTo(Verdict.WORTH_A_LOOK)

            incidents.value = listOf(recent, TestIncidents.incident(id = 4, verdict = Verdict.LIKELY_ATTACK))
            assertThat(expectMostRecentItem().shape).isEqualTo(VerdictShape.BURST)
            cancelAndIgnoreRemainingEvents()
        }
    }

    @Test
    fun anIncidentThatGotOlderThan24HoursLeavesTheVerdictAtTheNextRecheckNotByATimer() = runTest {
        var clock = now
        incidents.value = listOf(TestIncidents.incident(verdict = Verdict.WORTH_A_LOOK))

        aggregator { clock }.state().test {
            assertThat(expectMostRecentItem().verdict).isEqualTo(Verdict.WORTH_A_LOOK)

            val leavesAt = TestIncidents.incident().endEpochMs + ProtectionStateAggregator.VERDICT_WINDOW_MS + 1
            clock = leavesAt
            // No timer wakes the check: the shown verdict stays until someone looks.
            advanceTimeBy(leavesAt - now + 1)
            expectNoEvents()

            // The screen turns on, the tile starts to listen or the clock changes: the state is worked out again.
            rechecks.emit(Unit)
            val state = awaitItem()
            assertThat(state.verdict).isNull()
            assertThat(state.shape).isEqualTo(VerdictShape.CIRCLE)
            cancelAndIgnoreRemainingEvents()
        }
    }

    @Test
    fun aRecheckThatChangesNothingEmitsNothing() = runTest {
        incidents.value = listOf(TestIncidents.incident(verdict = Verdict.WORTH_A_LOOK))

        aggregator().state().test {
            expectMostRecentItem()
            rechecks.emit(Unit)
            rechecks.emit(Unit)
            expectNoEvents()
            cancelAndIgnoreRemainingEvents()
        }
    }

    @Test
    fun noTimerRunsWhileNoOpenIncidentIsInTheWindow() = runTest {
        aggregator().state().test {
            expectMostRecentItem()
            advanceTimeBy(24 * hour)
            expectNoEvents()
            cancelAndIgnoreRemainingEvents()
        }
    }

    @Test
    fun lockdownSetsTheLevelAndTheSubtitle() = runTest {
        policies.value = listOf(
            PolicyState(SIM_1, Level.GUARD, lockdown = ActiveLockdown.oneHour(0), updatedMs = 0),
            PolicyState(SIM_2, Level.WATCH, updatedMs = 0),
        )

        aggregator().state().test {
            val state = expectMostRecentItem()
            assertThat(state.lockdown).isTrue()
            assertThat(state.level).isEqualTo(Level.LOCKDOWN)
            assertThat(state.subtitle).isEqualTo(ProtectionSubtitle.LOCKDOWN_ON)
            assertThat(state.sims.first { it.sim == SIM_1 }.level).isEqualTo(Level.LOCKDOWN)
            assertThat(state.sims.first { it.sim == SIM_2 }.level).isEqualTo(Level.WATCH)
            cancelAndIgnoreRemainingEvents()
        }
    }

    @Test
    fun aDeviceLockdownCoversEverySim() {
        val state = ProtectionStateAggregator.reduce(
            incidents = emptyList(),
            policies = listOf(
                PolicyState(SimSlot.DEVICE, Level.WATCH, lockdown = ActiveLockdown.oneHour(0), updatedMs = 0),
                PolicyState(SIM_1, Level.WATCH, updatedMs = 0),
            ),
            sims = sims.value,
            tier = Tier.T1,
            monitoring = true,
            health = MonitoringState.LIVE,
            nowMs = now,
        )

        assertThat(state.sims.map { it.level }).containsExactly(Level.LOCKDOWN, Level.LOCKDOWN)
    }

    @Test
    fun unknownInputsNeverReadAsSafe() = runTest {
        val silent = ProtectionStateAggregator(
            openIncidents = emptyFlow(),
            policies = emptyFlow(),
            sims = emptyFlow(),
            tier = emptyFlow(),
            monitoringOn = emptyFlow(),
            health = emptyFlow(),
            nowMs = { now },
        )

        silent.state().test {
            val state = expectMostRecentItem()
            assertThat(state.verdictKnown).isFalse()
            assertThat(state.shape).isEqualTo(VerdictShape.UNKNOWN)
            assertThat(state.level).isNull()
            assertThat(state.tier).isNull()
            assertThat(state.monitoring).isNull()
            assertThat(state.health).isNull()
            assertThat(state.sims).isEmpty()
            cancelAndIgnoreRemainingEvents()
        }
    }
}
