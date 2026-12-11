package dev.nightjar.mast.enforcement.actions.telemetry_firewall

import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.core.api.action.ActualState
import dev.nightjar.mast.core.api.action.ApplyResult
import dev.nightjar.mast.core.api.action.DesiredState
import dev.nightjar.mast.core.api.action.Plan
import dev.nightjar.mast.core.api.action.PlanOutcome
import dev.nightjar.mast.core.api.action.PreflightResult
import dev.nightjar.mast.core.api.action.RevertResult
import dev.nightjar.mast.core.api.action.Target
import dev.nightjar.mast.core.api.action.VerifyResult
import dev.nightjar.mast.core.api.model.entity.JournalRecord
import dev.nightjar.mast.core.api.model.policy.JournalState
import dev.nightjar.mast.dal.api.plugin.RefuseReason
import dev.nightjar.mast.dal.api.plugin.SimSlot
import dev.nightjar.mast.dal.api.plugin.TxnId
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.runTest
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class TelemetryFirewallActionTest {
    private val target = Target(TelemetryFirewallAction.ID, SimSlot.DEVICE)

    private val on = TelemetryFirewallAction.ON
    private val off = TelemetryFirewallAction.OFF
    private val drift = TelemetryFirewallAction.DRIFT

    /** The bridge side: the rules in force, with the same checks as the bridge. */
    private class FakeFirewall(var rules: Set<Int> = emptySet()) : TelemetryFirewallPort {
        var module = true
        var failReads = false
        var refuse: String? = null
        var noEffect = false
        val calls = mutableListOf<String>()

        override suspend fun list(): FirewallRead = when {
            !module -> FirewallRead.NeedsModule
            failReads -> FirewallRead.Failed("read_failed")
            else -> FirewallRead.Rules(rules, attached = true)
        }

        override suspend fun replace(uids: Set<Int>, txn: TxnId): FirewallChange {
            calls += "replace $uids"
            if (!module) return FirewallChange.NeedsModule
            refuse?.let { return FirewallChange.Refused(it) }
            require(uids.all { TelemetryFirewallAction.isAppUid(it) }) { "the bridge refuses system uids" }
            if (!noEffect) rules = uids
            return FirewallChange.Done(rules)
        }

        override suspend fun clear(txn: TxnId): FirewallChange {
            calls += "clear"
            if (!module) return FirewallChange.NeedsModule
            if (!noEffect) rules = emptySet()
            return FirewallChange.Done(rules)
        }
    }

    private class FakeTargets(var uids: Set<Int>? = setOf(10_123, 10_456)) : TelemetryTargets {
        override suspend fun uids(): Set<Int>? = uids
    }

    private fun plan(from: String, to: String) = Plan(target, from, false, to, TelemetryFirewallAction.MECHANISM)

    private fun record(prev: String?, new: String, state: JournalState = JournalState.COMMITTED) = JournalRecord(
        txnId = TxnId(7),
        featureId = TelemetryFirewallAction.ID,
        actionId = TelemetryFirewallAction.ID,
        mechanism = TelemetryFirewallAction.MECHANISM,
        target = "telemetry_firewall/device",
        sim = SimSlot.DEVICE,
        prevValue = prev,
        newValue = new,
        state = state,
        committedMs = if (state == JournalState.COMMITTED) 2_000L else null,
        revertedMs = if (state == JournalState.REVERTED) 3_000L else null,
        abortReason = if (state == JournalState.ABORTED) "test" else null,
        trigger = "policy",
        begunMs = 1_000,
    )

    @Test
    fun `turning it on blocks the installed telemetry uids and reads back on`() = runTest {
        val firewall = FakeFirewall()
        val action = TelemetryFirewallAction(firewall, FakeTargets())

        val actual = action.observe(target)
        val outcome = action.plan(DesiredState(target, on, "test"), actual)

        assertThat(actual.value).isEqualTo(off)
        assertThat(outcome).isInstanceOf(PlanOutcome.Change::class.java)
        val change = (outcome as PlanOutcome.Change).plan
        assertThat(action.preflight(change)).isEqualTo(PreflightResult.Ready)
        assertThat(action.apply(change, TxnId(1))).isEqualTo(ApplyResult.Applied(on))
        assertThat(firewall.rules).containsExactly(10_123, 10_456)
        assertThat(action.verify(change)).isInstanceOf(VerifyResult.Verified::class.java)
    }

    @Test
    fun `turning it off removes every rule`() = runTest {
        val firewall = FakeFirewall(setOf(10_123, 10_456))
        val action = TelemetryFirewallAction(firewall, FakeTargets())

        assertThat(action.observe(target).value).isEqualTo(on)
        assertThat(action.apply(plan(on, off), TxnId(2))).isEqualTo(ApplyResult.Applied(off))
        assertThat(firewall.rules).isEmpty()
    }

    @Test
    fun `system uids from the targets never reach the bridge`() = runTest {
        val firewall = FakeFirewall()
        val action = TelemetryFirewallAction(firewall, FakeTargets(setOf(1000, 1001, 10_123, 1_010_123)))

        action.apply(plan(off, on), TxnId(1))

        assertThat(firewall.rules).containsExactly(10_123, 1_010_123)
    }

    @Test
    fun `changed uids after an app update count as drift and are applied again`() = runTest {
        val firewall = FakeFirewall(setOf(10_123, 10_456))
        val targets = FakeTargets()
        val action = TelemetryFirewallAction(firewall, targets)
        targets.uids = setOf(10_123, 10_789)

        val actual = action.observe(target)
        val outcome = action.plan(DesiredState(target, on, "test"), actual)

        assertThat(actual.value).isEqualTo(drift)
        val change = (outcome as PlanOutcome.Change).plan
        assertThat(action.apply(change, TxnId(3))).isEqualTo(ApplyResult.Applied(on))
        assertThat(firewall.rules).containsExactly(10_123, 10_789)
    }

    @Test
    fun `after a reboot no rule is in force so the state is off and on is planned again`() = runTest {
        val action = TelemetryFirewallAction(FakeFirewall(emptySet()), FakeTargets())

        val outcome = action.plan(DesiredState(target, on, "test"), action.observe(target))

        assertThat(outcome).isInstanceOf(PlanOutcome.Change::class.java)
    }

    @Test
    fun `without listed packages turning it on is refused`() = runTest {
        val action = TelemetryFirewallAction(FakeFirewall(), FakeTargets(emptySet()))

        val result = action.preflight(plan(off, on))

        assertThat(result).isInstanceOf(PreflightResult.Refused::class.java)
        assertThat((result as PreflightResult.Refused).reason).isEqualTo(RefuseReason.NOT_AVAILABLE)
        assertThat(action.apply(plan(off, on), TxnId(1))).isInstanceOf(ApplyResult.Refused::class.java)
    }

    @Test
    fun `without the boot module the state is unknown and nothing is planned`() = runTest {
        val firewall = FakeFirewall().apply { module = false }
        val action = TelemetryFirewallAction(firewall, FakeTargets())

        val actual = action.observe(target)

        assertThat(actual).isEqualTo(ActualState.unknown(target))
        assertThat(action.plan(DesiredState(target, on, "test"), actual)).isEqualTo(PlanOutcome.Unknown)
    }

    @Test
    fun `without a port the action is not supported`() = runTest {
        val action = TelemetryFirewallAction(null, FakeTargets())

        assertThat(action.observe(target)).isEqualTo(ActualState.unknown(target))
        assertThat(action.preflight(plan(off, on))).isEqualTo(PreflightResult.Unsupported)
        assertThat(action.apply(plan(off, on), TxnId(1))).isEqualTo(ApplyResult.Unsupported)
    }

    @Test
    fun `turning it on runs at once`() = runTest {
        val firewall = FakeFirewall()
        val action = TelemetryFirewallAction(firewall, FakeTargets())

        assertThat(action.apply(plan(off, on), TxnId(1))).isEqualTo(ApplyResult.Applied(on))
        assertThat(testScheduler.currentTime).isEqualTo(0L)
    }

    @Test
    fun `turning it off and a revert to off run at once`() = runTest {
        val firewall = FakeFirewall(setOf(10_123, 10_456))
        val action = TelemetryFirewallAction(firewall, FakeTargets())

        assertThat(action.apply(plan(on, off), TxnId(1))).isEqualTo(ApplyResult.Applied(off))
        firewall.rules = setOf(10_123, 10_456)
        assertThat(action.revert(record(prev = off, new = on))).isEqualTo(RevertResult.Reverted(off))
        assertThat(firewall.rules).isEmpty()
    }

    @Test
    fun `a changed state before the apply is refused`() = runTest {
        val action = TelemetryFirewallAction(FakeFirewall(setOf(10_123, 10_456)), FakeTargets())

        val result = action.apply(plan(off, on), TxnId(1))

        assertThat(result).isInstanceOf(ApplyResult.Refused::class.java)
        assertThat((result as ApplyResult.Refused).reason).isEqualTo(RefuseReason.PREV_MISMATCH)
    }

    @Test
    fun `a change without effect reads back the old value`() = runTest {
        val firewall = FakeFirewall().apply { noEffect = true }
        val action = TelemetryFirewallAction(firewall, FakeTargets())

        assertThat(action.apply(plan(off, on), TxnId(1))).isEqualTo(ApplyResult.Applied(off))
    }

    @Test
    fun `a revert to on blocks the uids again`() = runTest {
        val firewall = FakeFirewall()
        val action = TelemetryFirewallAction(firewall, FakeTargets())

        assertThat(action.revert(record(prev = on, new = off))).isEqualTo(RevertResult.Reverted(on))
        assertThat(firewall.rules).containsExactly(10_123, 10_456)
    }

    @Test
    fun `a revert to a drifted state removes every rule`() = runTest {
        val firewall = FakeFirewall(setOf(10_123, 10_456))
        val action = TelemetryFirewallAction(firewall, FakeTargets())

        assertThat(action.revert(record(prev = drift, new = on))).isEqualTo(RevertResult.Reverted(off))
        assertThat(firewall.rules).isEmpty()
    }

    @Test
    fun `a revert to off clears even when the rules cannot be read`() = runTest {
        val firewall = FakeFirewall(setOf(10_123)).apply { failReads = true }
        val action = TelemetryFirewallAction(firewall, FakeTargets())

        action.revert(record(prev = off, new = on))

        assertThat(firewall.calls).containsExactly("clear")
        assertThat(firewall.rules).isEmpty()
    }

    @Test
    fun `a change with rules that cannot be read still applies and says the old rules were not saved`() = runTest {
        val firewall = FakeFirewall(emptySet()).apply { failReads = true }
        val action = TelemetryFirewallAction(firewall, FakeTargets())

        val result = action.apply(plan(off, on), TxnId(1))

        assertThat(firewall.calls.any { it.startsWith("replace") }).isTrue()
        // The read-back also fails here, so the result is uncertain, never a refusal.
        assertThat(result).isNotInstanceOf(ApplyResult.Refused::class.java)
    }

    @Test
    fun `a revert to on with rules that cannot be read still puts the rules back`() = runTest {
        val firewall = FakeFirewall(emptySet()).apply { failReads = true }
        val action = TelemetryFirewallAction(firewall, FakeTargets())

        val result = action.revert(record(prev = on, new = off))

        assertThat(firewall.calls.any { it.startsWith("replace") }).isTrue()
        assertThat(result).isNotInstanceOf(RevertResult.Refused::class.java)
    }

    @Test
    fun `a revert with no known earlier rules has nothing to revert`() = runTest {
        val firewall = FakeFirewall(setOf(10_123))
        val action = TelemetryFirewallAction(firewall, FakeTargets())

        val result = action.revert(record(prev = null, new = on))

        assertThat(result).isInstanceOf(RevertResult.NothingToRevert::class.java)
        assertThat(firewall.calls).isEmpty()
    }

    @Test
    fun `a revert of an already reverted record changes nothing`() = runTest {
        val firewall = FakeFirewall(setOf(10_123, 10_456))
        val action = TelemetryFirewallAction(firewall, FakeTargets())

        val result = action.revert(record(prev = off, new = on, state = JournalState.REVERTED))

        assertThat(result).isInstanceOf(RevertResult.NothingToRevert::class.java)
        assertThat(firewall.calls).isEmpty()
    }

    @Test
    fun `the feature values encode to on and off only`() {
        assertThat(TelemetryFirewallAction.encode("on")).isEqualTo(on)
        assertThat(TelemetryFirewallAction.encode("off")).isEqualTo(off)
        assertThat(TelemetryFirewallAction.encode("shield_off")).isNull()
    }

    @Test
    fun `app uids are app ids 10000 to 19999 of any user`() {
        assertThat(TelemetryFirewallAction.isAppUid(10_000)).isTrue()
        assertThat(TelemetryFirewallAction.isAppUid(19_999)).isTrue()
        assertThat(TelemetryFirewallAction.isAppUid(1_010_123)).isTrue()
        assertThat(TelemetryFirewallAction.isAppUid(9_999)).isFalse()
        assertThat(TelemetryFirewallAction.isAppUid(20_000)).isFalse()
        assertThat(TelemetryFirewallAction.isAppUid(-1)).isFalse()
    }
}
