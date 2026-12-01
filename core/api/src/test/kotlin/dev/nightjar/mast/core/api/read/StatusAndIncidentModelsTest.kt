package dev.nightjar.mast.core.api.read

import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.core.api.model.detection.IncidentId
import dev.nightjar.mast.core.api.model.detection.Verdict
import dev.nightjar.mast.dal.api.plugin.SimSlot
import nightjar.contract.v1.NetType
import org.junit.Test
import kotlin.test.assertFailsWith

class StatusAndIncidentModelsTest {

    private val encryptionOff = CheckSummary(
        kind = CheckKind.ENCRYPTION,
        state = CheckState.FLAGGED,
        verdict = Verdict.LIKELY_ATTACK,
        sim = SIM0,
        incidentId = IncidentId(1),
        atMs = ATTACK_MS,
        durationMs = 180_000,
    )
    private val downgrade = CheckSummary(
        kind = CheckKind.NETWORK_TYPE,
        state = CheckState.FLAGGED,
        verdict = Verdict.WORTH_A_LOOK,
        sim = SIM0,
        atMs = ATTACK_MS,
        fromNetType = NetType.NET_TYPE_NR_SA,
        toNetType = NetType.NET_TYPE_GSM,
    )
    private val flaggedIdentity = CheckSummary(
        kind = CheckKind.IDENTITY_REQUESTS,
        state = CheckState.FLAGGED,
        verdict = Verdict.WORTH_A_LOOK,
        sim = SIM1,
    )
    private val identity = CheckSummary(kind = CheckKind.IDENTITY_REQUESTS, state = CheckState.CLEAR)

    private fun status(
        verdict: Verdict? = Verdict.LIKELY_ATTACK,
        lead: IncidentId? = IncidentId(1),
        protectedByAction: Boolean = true,
        checks: List<CheckSummary> = listOf(encryptionOff, downgrade, flaggedIdentity, identity),
        sims: List<SimStatus> = listOf(testSimStatus(SIM0), testSimStatus(SIM1)),
    ): StatusSummary = StatusSummary(
        verdict = verdict,
        leadIncident = lead,
        protectedByAction = protectedByAction,
        checks = checks,
        sims = sims,
        monitoring = MonitoringState.LIVE,
        updatedMs = ATTACK_MS,
    )

    private fun emptyStatus(updatedMs: Long): StatusSummary = StatusSummary(
        verdict = null,
        checks = emptyList(),
        sims = emptyList(),
        monitoring = MonitoringState.LIVE,
        updatedMs = updatedMs,
    )

    @Test
    fun statusHoldsTheAttackDayOfTheDesignSeed() {
        val summary = status()
        assertThat(summary.verdict).isEqualTo(Verdict.LIKELY_ATTACK)
        assertThat(summary.checks.map { it.kind }).containsExactly(
            CheckKind.ENCRYPTION, CheckKind.NETWORK_TYPE, CheckKind.IDENTITY_REQUESTS, CheckKind.IDENTITY_REQUESTS,
        ).inOrder()
    }

    @Test
    fun aClearStatusHasNoIncidentAndNoAction() {
        val clear = status(verdict = null, lead = null, protectedByAction = false, checks = listOf(identity))
        assertThat(clear.verdict).isNull()
        assertFailsWith<IllegalArgumentException> {
            status(verdict = null, protectedByAction = false, checks = listOf(identity))
        }
        assertFailsWith<IllegalArgumentException> { status(lead = null, protectedByAction = true) }
    }

    @Test
    fun theVerdictCannotBeWeakerThanAnyCheck() {
        assertFailsWith<IllegalArgumentException> { status(verdict = Verdict.WORTH_A_LOOK) }
        assertFailsWith<IllegalArgumentException> {
            status(verdict = null, lead = null, protectedByAction = false, checks = listOf(flaggedIdentity))
        }
        // A stronger overall verdict than every check is allowed, for example from another incident type.
        val stronger = status(checks = listOf(flaggedIdentity, identity))
        assertThat(stronger.verdict).isEqualTo(Verdict.LIKELY_ATTACK)
        // An equal verdict is allowed.
        val equal = status(verdict = Verdict.WORTH_A_LOOK, checks = listOf(flaggedIdentity))
        assertThat(equal.verdict).isEqualTo(Verdict.WORTH_A_LOOK)
    }

    @Test
    fun verdictStrengthFollowsTheVerdictCode() {
        assertThat(Verdict.LIKELY_ATTACK.isStrongerThan(Verdict.WORTH_A_LOOK)).isTrue()
        assertThat(Verdict.WORTH_A_LOOK.isStrongerThan(Verdict.INFO)).isTrue()
        assertThat(Verdict.INFO.isStrongerThan(Verdict.LIKELY_ATTACK)).isFalse()
        assertThat(Verdict.INFO.isStrongerThan(Verdict.INFO)).isFalse()
    }

    @Test
    fun eachCheckAppearsOnceForEachSim() {
        val flaggedIdentitySim0 = flaggedIdentity.copy(sim = SIM0)
        val dualSim = status(checks = listOf(encryptionOff, flaggedIdentity, flaggedIdentitySim0))
        assertThat(dualSim.checks.filter { it.kind == CheckKind.IDENTITY_REQUESTS }.map { it.sim })
            .containsExactly(SIM1, SIM0)
        val allSims = identity.copy(sim = null)
        val perSim = identity.copy(sim = SIM0)
        assertThat(status(checks = listOf(encryptionOff, allSims, perSim)).checks).hasSize(3)
        assertFailsWith<IllegalArgumentException> { status(checks = listOf(encryptionOff, encryptionOff)) }
        assertFailsWith<IllegalArgumentException> { status(checks = listOf(encryptionOff, identity, identity)) }
    }

    @Test
    fun eachSimAppearsOnce() {
        assertFailsWith<IllegalArgumentException> { status(sims = listOf(testSimStatus(SIM0), testSimStatus(SIM0))) }
    }

    @Test
    fun onlyAFlaggedCheckHasAVerdict() {
        val notSeen = CheckSummary(CheckKind.IDENTITY_REQUESTS, CheckState.NOT_SEEN, sim = SIM1)
        assertThat(notSeen.verdict).isNull()
        assertFailsWith<IllegalArgumentException> {
            CheckSummary(CheckKind.NETWORK_TYPE, CheckState.NOT_SEEN, verdict = Verdict.INFO)
        }
        assertFailsWith<IllegalArgumentException> {
            CheckSummary(CheckKind.NETWORK_TYPE, CheckState.CLEAR, verdict = Verdict.INFO)
        }
        assertFailsWith<IllegalArgumentException> { CheckSummary(CheckKind.NETWORK_TYPE, CheckState.FLAGGED) }
    }

    @Test
    fun aNotSeenCheckDoesNotNeedAVerdict() {
        val notSeen = CheckSummary(CheckKind.ENCRYPTION, CheckState.NOT_SEEN)
        val summary = status(verdict = null, lead = null, protectedByAction = false, checks = listOf(notSeen))
        assertThat(summary.checks.single().state).isEqualTo(CheckState.NOT_SEEN)
    }

    @Test
    fun statusAllowsNoChecksAndNoSims() {
        val starting = StatusSummary(
            verdict = null,
            checks = emptyList(),
            sims = emptyList(),
            monitoring = MonitoringState.STARTING,
            updatedMs = 0,
        )
        assertThat(starting.monitoring).isEqualTo(MonitoringState.STARTING)
    }

    @Test
    fun checkSummaryRejectsBadValues() {
        val clear = CheckState.CLEAR
        assertFailsWith<IllegalArgumentException> { CheckSummary(CheckKind.NETWORK_TYPE, clear, sim = SimSlot.DEVICE) }
        assertFailsWith<IllegalArgumentException> { CheckSummary(CheckKind.NETWORK_TYPE, clear, incidentId = IncidentId(1)) }
        assertFailsWith<IllegalArgumentException> { CheckSummary(CheckKind.NETWORK_TYPE, clear, atMs = -1) }
        assertFailsWith<IllegalArgumentException> { CheckSummary(CheckKind.ENCRYPTION, clear, durationMs = -1) }
        assertFailsWith<IllegalArgumentException> { emptyStatus(updatedMs = -1) }
    }

    @Test
    fun anOpenedIncidentHasNoPreviousVerdictAndRaisesTheVerdict() {
        val opened = IncidentUpdate(testIncident(), IncidentChange.OPENED)
        assertThat(opened.raisedVerdict).isTrue()
        assertFailsWith<IllegalArgumentException> {
            IncidentUpdate(testIncident(), IncidentChange.OPENED, previousVerdict = Verdict.INFO)
        }
    }

    @Test
    fun anUpdateRaisesTheVerdictOnlyWhenItGetsStronger() {
        val updated = IncidentChange.UPDATED
        val raised = IncidentUpdate(testIncident(verdict = Verdict.LIKELY_ATTACK), updated, Verdict.WORTH_A_LOOK)
        val lowered = IncidentUpdate(testIncident(verdict = Verdict.WORTH_A_LOOK), updated, Verdict.LIKELY_ATTACK)
        val same = IncidentUpdate(testIncident(verdict = Verdict.INFO), updated, Verdict.INFO)
        assertThat(raised.raisedVerdict).isTrue()
        assertThat(lowered.raisedVerdict).isFalse()
        assertThat(same.raisedVerdict).isFalse()
        assertFailsWith<IllegalArgumentException> { IncidentUpdate(testIncident(), IncidentChange.UPDATED) }
    }

    @Test
    fun aClosedIncidentCannotBeOpen() {
        val closed = IncidentUpdate(testIncident(open = false), IncidentChange.CLOSED, Verdict.LIKELY_ATTACK)
        assertThat(closed.raisedVerdict).isFalse()
        assertFailsWith<IllegalArgumentException> {
            IncidentUpdate(testIncident(open = true), IncidentChange.CLOSED, Verdict.LIKELY_ATTACK)
        }
    }
}
