package dev.nightjar.mast.policy.lockdown.onattack

import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.core.api.fakes.service.FakeClock
import dev.nightjar.mast.core.api.model.detection.Verdict
import dev.nightjar.mast.core.api.model.policy.ActiveLockdown
import dev.nightjar.mast.core.api.model.policy.LockdownEnd
import dev.nightjar.mast.dal.api.plugin.SimSlot
import dev.nightjar.mast.policy.lockdown.session.LockdownController
import dev.nightjar.mast.policy.lockdown.session.LockdownOutcome
import dev.nightjar.mast.policy.lockdown.session.LockdownPreview
import dev.nightjar.mast.policy.lockdown.session.LockdownSimResult
import dev.nightjar.mast.policy.triggers.incident.IncidentFixtures.NOW
import dev.nightjar.mast.policy.triggers.incident.IncidentFixtures.SIM0
import dev.nightjar.mast.policy.triggers.incident.IncidentFixtures.SIM1
import dev.nightjar.mast.policy.triggers.incident.IncidentFixtures.incident
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.test.runTest
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class LockdownOnAttackTest {

    /** An in-memory Lockdown controller that records each start. */
    private class FakeController(private val clock: FakeClock) : LockdownController {
        val state = MutableStateFlow<Map<SimSlot, ActiveLockdown>>(emptyMap())
        val starts = ArrayList<Pair<SimSlot?, LockdownEnd>>()
        var notSaved = false
        var fail = false

        override val sessions: StateFlow<Map<SimSlot, ActiveLockdown>> = state

        override suspend fun preview(sim: SimSlot): LockdownPreview? = null

        override suspend fun start(sim: SimSlot?, end: LockdownEnd): List<LockdownSimResult> {
            starts += sim to end
            if (fail) throw IllegalStateException("store failed")
            val target = sim ?: return emptyList()
            if (notSaved) return listOf(LockdownSimResult(target, LockdownOutcome.NOT_SAVED, null, emptyList(), "not_saved"))
            val now = clock.wallMs()
            val session = ActiveLockdown(end, now, now + HOUR_MS)
            val outcome = if (state.value[target] == null) LockdownOutcome.STARTED else LockdownOutcome.REPLACED
            state.value = state.value + (target to session)
            return listOf(LockdownSimResult(target, outcome, session, emptyList()))
        }

        /** Runs inside [startIfNone] before its check, like a manual start that wins the lock first. */
        var beforeStartIfNone: (() -> Unit)? = null
        val startIfNoneCalls = ArrayList<Pair<SimSlot?, LockdownEnd>>()

        override suspend fun startIfNone(sim: SimSlot?, end: LockdownEnd): List<LockdownSimResult> {
            startIfNoneCalls += sim to end
            beforeStartIfNone?.invoke()
            val target = sim ?: return emptyList()
            val current = state.value[target]
            if (current != null) {
                return listOf(LockdownSimResult(target, LockdownOutcome.ALREADY_ACTIVE, current, emptyList()))
            }
            return start(sim, end)
        }

        override suspend fun stop(sim: SimSlot?): List<LockdownSimResult> {
            val target = sim ?: return emptyList()
            state.value = state.value - target
            return listOf(LockdownSimResult(target, LockdownOutcome.STOPPED, null, emptyList()))
        }

        override suspend fun placeExited(placeKey: String): List<LockdownSimResult> = emptyList()

        fun manual(sim: SimSlot) {
            state.value = state.value + (sim to ActiveLockdown(LockdownEnd.UNTIL_STOPPED, clock.wallMs()))
        }
    }

    private val clock = FakeClock(startWallMs = NOW)
    private val controller = FakeController(clock)
    private val switches = HashMap<SimSlot, Boolean>()

    private fun subject(
        roster: List<SimSlot> = listOf(SIM0, SIM1),
        switch: AttackLockdownSwitch = AttackLockdownSwitch { switches[it] == true },
    ) = LockdownOnAttack(controller, switch, { roster })

    @Test
    fun aLikelyAttackWithTheShieldOnStartsAOneHourLockdown() = runTest {
        switches[SIM0] = true
        val results = subject().onIncident(incident(sims = setOf(SIM0)))

        assertThat(results).containsExactly(AttackLockdownResult(SIM0, AttackLockdownOutcome.STARTED))
        assertThat(controller.starts).containsExactly(SIM0 to LockdownEnd.ONE_HOUR)
    }

    @Test
    fun theShieldIsOffByDefault() = runTest {
        val results = subject().onIncident(incident(sims = setOf(SIM0)))

        assertThat(results).containsExactly(AttackLockdownResult(SIM0, AttackLockdownOutcome.SWITCH_OFF))
        assertThat(controller.starts).isEmpty()
    }

    @Test
    fun aSecondAttackWhileActiveExtendsNothing() = runTest {
        switches[SIM0] = true
        val subject = subject()

        subject.onIncident(incident(id = 1, sims = setOf(SIM0)))
        val session = controller.state.value[SIM0]
        clock.advanceMs(10 * 60_000L)
        val second = subject.onIncident(incident(id = 2, sims = setOf(SIM0)))

        assertThat(second).containsExactly(AttackLockdownResult(SIM0, AttackLockdownOutcome.ALREADY_ACTIVE))
        assertThat(controller.starts).hasSize(1)
        assertThat(controller.state.value[SIM0]).isEqualTo(session)
    }

    @Test
    fun aManualLockdownIsNeverReplaced() = runTest {
        switches[SIM0] = true
        controller.manual(SIM0)

        val results = subject().onIncident(incident(sims = setOf(SIM0)))

        assertThat(results).containsExactly(AttackLockdownResult(SIM0, AttackLockdownOutcome.ALREADY_ACTIVE))
        assertThat(controller.starts).isEmpty()
        assertThat(controller.state.value[SIM0]?.end).isEqualTo(LockdownEnd.UNTIL_STOPPED)
    }

    @Test
    fun theAutomaticStartUsesStartIfNone() = runTest {
        switches[SIM0] = true

        subject().onIncident(incident(sims = setOf(SIM0)))

        assertThat(controller.startIfNoneCalls).containsExactly(SIM0 to LockdownEnd.ONE_HOUR)
    }

    @Test
    fun aManualLockdownThatStartsJustBeforeTheAutomaticOneIsKept() = runTest {
        switches[SIM0] = true
        // The manual start wins the session lock after the check of the attack reaction.
        controller.beforeStartIfNone = { controller.manual(SIM0) }

        val results = subject().onIncident(incident(sims = setOf(SIM0)))

        assertThat(results).containsExactly(AttackLockdownResult(SIM0, AttackLockdownOutcome.ALREADY_ACTIVE))
        assertThat(controller.starts).isEmpty()
        assertThat(controller.state.value[SIM0]?.end).isEqualTo(LockdownEnd.UNTIL_STOPPED)
    }

    @Test
    fun eachTransitionStartsAtOnceWithNoLimit() = runTest {
        switches[SIM0] = true
        val subject = subject()

        subject.onIncident(incident(id = 1, sims = setOf(SIM0)))
        controller.stop(SIM0)
        val second = subject.onIncident(incident(id = 2, sims = setOf(SIM0)))

        assertThat(second).containsExactly(AttackLockdownResult(SIM0, AttackLockdownOutcome.STARTED))
        assertThat(controller.starts).hasSize(2)
    }

    @Test
    fun oneIncidentStartsItsLockdownOnce() = runTest {
        switches[SIM0] = true
        val subject = subject()
        subject.onIncident(incident(id = 1, sims = setOf(SIM0)))
        controller.stop(SIM0)

        val fold = subject.onIncident(incident(id = 1, sims = setOf(SIM0)))

        assertThat(fold).containsExactly(AttackLockdownResult(null, AttackLockdownOutcome.ALREADY_HANDLED))
        assertThat(controller.starts).hasSize(1)
    }

    @Test
    fun worthALookInfoAndClosedIncidentsStartNothing() = runTest {
        switches[SIM0] = true
        val subject = subject()
        val reports = listOf(
            incident(verdict = Verdict.WORTH_A_LOOK),
            incident(verdict = Verdict.INFO),
            incident(open = false),
        )
        for (report in reports) {
            assertThat(subject.onIncident(report)).containsExactly(AttackLockdownResult(null, AttackLockdownOutcome.NOT_AN_ATTACK))
        }
        assertThat(controller.starts).isEmpty()
    }

    @Test
    fun aDeviceWideAttackLocksEverySimWithTheShieldOn() = runTest {
        switches[SIM0] = true
        switches[SIM1] = false

        val results = subject().onIncident(incident(sims = setOf(SimSlot.DEVICE)))

        assertThat(results).containsExactly(
            AttackLockdownResult(SIM0, AttackLockdownOutcome.STARTED),
            AttackLockdownResult(SIM1, AttackLockdownOutcome.SWITCH_OFF),
        ).inOrder()
        assertThat(controller.starts).containsExactly(SIM0 to LockdownEnd.ONE_HOUR)
    }

    @Test
    fun aDeviceWideAttackWithoutSimsReportsNoSim() = runTest {
        val results = subject(roster = listOf(SimSlot.DEVICE)).onIncident(incident(sims = setOf(SimSlot.DEVICE)))

        assertThat(results).containsExactly(AttackLockdownResult(null, AttackLockdownOutcome.NO_SIM))
    }

    @Test
    fun theStartRunsAtOnce() = runTest {
        switches[SIM0] = true

        val results = subject().onIncident(incident(sims = setOf(SIM0)))

        assertThat(results).containsExactly(AttackLockdownResult(SIM0, AttackLockdownOutcome.STARTED))
        assertThat(controller.starts).hasSize(1)
        assertThat(testScheduler.currentTime).isEqualTo(0L)
    }

    @Test
    fun aShieldThatIsOffStartsNothing() = runTest {
        val results = subject().onIncident(incident(sims = setOf(SIM0)))

        assertThat(results).containsExactly(AttackLockdownResult(SIM0, AttackLockdownOutcome.SWITCH_OFF))
        assertThat(controller.starts).isEmpty()
    }

    @Test
    fun aLockdownThatCannotBeSavedIsReportedAndCanTryAgain() = runTest {
        switches[SIM0] = true
        controller.notSaved = true
        val subject = subject()

        assertThat(subject.onIncident(incident(id = 1, sims = setOf(SIM0))))
            .containsExactly(AttackLockdownResult(SIM0, AttackLockdownOutcome.NOT_SAVED))

        controller.notSaved = false
        controller.fail = true
        assertThat(subject.onIncident(incident(id = 1, sims = setOf(SIM0))))
            .containsExactly(AttackLockdownResult(SIM0, AttackLockdownOutcome.NOT_SAVED))
    }

    @Test
    fun aSwitchThatCannotBeReadCountsAsOff() = runTest {
        val results = subject(switch = { throw IllegalStateException("unreadable") }).onIncident(incident(sims = setOf(SIM0)))

        assertThat(results).containsExactly(AttackLockdownResult(SIM0, AttackLockdownOutcome.SWITCH_OFF))
    }

    private companion object {
        const val HOUR_MS: Long = 60L * 60 * 1000
    }
}
