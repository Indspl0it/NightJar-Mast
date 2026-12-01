package dev.nightjar.mast.enforcement.actions.network_hint_policy

import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.core.api.action.DesiredState
import dev.nightjar.mast.core.api.action.PlanOutcome
import dev.nightjar.mast.core.api.action.PreflightResult
import dev.nightjar.mast.core.api.action.RevertResult
import dev.nightjar.mast.core.api.action.Target
import dev.nightjar.mast.dal.api.plugin.RefuseReason
import dev.nightjar.mast.dal.api.plugin.SimSlot
import dev.nightjar.mast.enforcement.mechanisms.nettype.Masks
import dev.nightjar.mast.enforcement.mechanisms.nettype.NetRig
import dev.nightjar.mast.enforcement.mechanisms.nettype.NetworkTypeBits
import dev.nightjar.mast.enforcement.mechanisms.nettype.NetworkTypeMechanism
import dev.nightjar.mast.enforcement.runtime.EnforcementRequest
import dev.nightjar.mast.enforcement.runtime.TransactionOutcome
import kotlinx.coroutines.test.runTest
import nightjar.contract.v1.CellKey
import nightjar.contract.v1.CellObserved
import nightjar.contract.v1.DisallowedNetTypeHint
import nightjar.contract.v1.NetType
import nightjar.contract.v1.NormalizedEvent
import org.junit.Test

class NetworkHintPolicyActionTest {
    private class MemoryHintStore : HintStore {
        var saved: Map<String, Long> = emptyMap()

        override suspend fun load(): Map<String, Long> = saved

        override suspend fun save(hints: Map<String, Long>) {
            saved = hints
        }
    }

    private val net = NetRig()
    private val store = MemoryHintStore()
    private val hints = NetworkHints(store)
    private val action = NetworkHintPolicyAction(
        NetworkTypeMechanism(net.controller, NetworkHintPolicyAction.FEATURE),
        hints,
    )
    private val sim0 = Target(NetworkHintPolicyAction.ID, SimSlot(0))

    private fun registered(sim: Int, mcc: String, mnc: String) = NormalizedEvent(
        sim = sim,
        cell_observed = CellObserved(cell = CellKey(mcc = mcc, mnc = mnc), serving = true, registered = true),
    )

    private fun hint(mcc: String, mnc: String, vararg types: NetType) = NormalizedEvent(
        sim = -1,
        disallowed_net_type_hint = DisallowedNetTypeHint(plmn_mcc = mcc, plmn_mnc = mnc, net_types = types.toList()),
    )

    @Test
    fun `on and off are encoded and other values are not`() {
        assertThat(NetworkHintPolicyAction.encode("on")).isEqualTo(NetworkHintPolicyAction.FOLLOW)
        assertThat(NetworkHintPolicyAction.encode("off")).isEqualTo(NetworkHintPolicyAction.OFF)
        assertThat(NetworkHintPolicyAction.encode("suggest")).isNull()
    }

    @Test
    fun `without a hint the action blocks nothing`() = runTest {
        hints.onEvent(registered(0, "001", "01"))

        val outcome = action.plan(DesiredState(sim0, NetworkHintPolicyAction.FOLLOW, "test"), action.observe(sim0))

        assertThat(outcome).isEqualTo(PlanOutcome.NoChange)
    }

    @Test
    fun `a hint for the registered network blocks its types and the revert allows them again`() = runTest {
        assertThat(hints.onEvent(hint("001", "01", NetType.NET_TYPE_UMTS, NetType.NET_TYPE_LTE))).isTrue()
        assertThat(hints.onEvent(registered(0, "001", "01"))).isTrue()
        assertThat(store.saved).containsExactly("001-01", NetworkTypeBits.THREE_G)

        val outcome = net.rig.runtime.execute(
            EnforcementRequest(action, DesiredState(sim0, NetworkHintPolicyAction.FOLLOW, "test"), "test"),
        )

        assertThat(outcome).isInstanceOf(TransactionOutcome.Committed::class.java)
        assertThat(action.observe(sim0).value).isEqualTo(NetworkTypeBits.toHex(NetworkTypeBits.THREE_G))
        val record = net.rig.journal.persisted.first { it.featureId == NetworkHintPolicyAction.ID }
        assertThat(action.revert(record)).isInstanceOf(RevertResult.Reverted::class.java)
        assertThat(net.mask()).isEqualTo(Masks.BASELINE)
    }

    @Test
    fun `another network removes the block at the next plan`() = runTest {
        hints.onEvent(hint("001", "01", NetType.NET_TYPE_GSM))
        hints.onEvent(registered(0, "001", "01"))
        net.rig.runtime.execute(EnforcementRequest(action, DesiredState(sim0, NetworkHintPolicyAction.FOLLOW, "test"), "test"))

        hints.onEvent(registered(0, "001", "02"))
        val outcome = action.plan(DesiredState(sim0, NetworkHintPolicyAction.FOLLOW, "test"), action.observe(sim0))

        assertThat((outcome as PlanOutcome.Change).plan.newValue).isEqualTo(NetworkTypeBits.toHex(0L))
    }

    @Test
    fun `a 2G hint asks the voice check and a refusal keeps 2G on`() = runTest {
        net.voice.answer = PreflightResult.Refused(RefuseReason.NOT_AVAILABLE, "ims_not_registered")
        hints.onEvent(hint("001", "01", NetType.NET_TYPE_GSM))
        hints.onEvent(registered(0, "001", "01"))

        val outcome = net.rig.runtime.execute(
            EnforcementRequest(action, DesiredState(sim0, NetworkHintPolicyAction.FOLLOW, "test"), "test"),
        )

        assertThat(outcome).isInstanceOf(TransactionOutcome.Aborted::class.java)
        assertThat((outcome as TransactionOutcome.Aborted).reason).contains("ims_not_registered")
        assertThat(net.voice.asked).containsExactly(0)
        assertThat(net.mask()).isEqualTo(Masks.BASELINE)
    }
}
