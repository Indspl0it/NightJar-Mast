package dev.nightjar.mast.enforcement.actions.block_2g

import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.core.api.action.ActionPlugin
import dev.nightjar.mast.core.api.action.ActualState
import dev.nightjar.mast.core.api.action.ApplyResult
import dev.nightjar.mast.core.api.action.ChangeKind
import dev.nightjar.mast.core.api.action.DesiredState
import dev.nightjar.mast.core.api.action.Plan
import dev.nightjar.mast.core.api.action.PlanOutcome
import dev.nightjar.mast.core.api.action.PreflightResult
import dev.nightjar.mast.core.api.action.RevertResult
import dev.nightjar.mast.core.api.action.Target
import dev.nightjar.mast.core.api.action.VerifyResult
import dev.nightjar.mast.core.api.model.entity.JournalRecord
import dev.nightjar.mast.dal.api.plugin.CORE_API_LEVEL
import dev.nightjar.mast.dal.api.plugin.PluginMeta
import dev.nightjar.mast.dal.api.plugin.TxnId
import dev.nightjar.mast.enforcement.actions.root_toggle.RootToggleFeatures
import kotlinx.coroutines.test.runTest
import org.junit.Test
import javax.inject.Provider

/** The voice guard never fights the "VoLTE and Wi-Fi calling" feature when it keeps VoLTE off. */
class UserVolteOffTest {
    /** The feature, with the value that it enforces on each SIM. */
    private class KillFeature(val values: Map<Int, String>) : ActionPlugin {
        override val featureId: String = RootToggleFeatures.VOLTE_VOWIFI_ID
        override val signallingCost: Boolean = true
        override val meta: PluginMeta = PluginMeta(featureId, 1, CORE_API_LEVEL..CORE_API_LEVEL, emptySet(), emptySet())

        override suspend fun changeKind(desired: DesiredState): ChangeKind = ChangeKind(meta.id)

        override suspend fun observe(target: Target): ActualState =
            values[target.sim.index]?.let { ActualState(target, it) } ?: ActualState.unknown(target)

        override suspend fun plan(desired: DesiredState, actual: ActualState): PlanOutcome = PlanOutcome.Unknown

        override suspend fun preflight(plan: Plan): PreflightResult = PreflightResult.Ready

        override suspend fun apply(plan: Plan, txn: TxnId): ApplyResult = ApplyResult.Unsupported

        override suspend fun verify(plan: Plan): VerifyResult = VerifyResult.of(plan, observe(plan.target))

        override suspend fun revert(record: JournalRecord): RevertResult = RevertResult.Unsupported
    }

    private fun held(values: Map<Int, String>) =
        VoiceGuardModule.userVolteOff(Provider { setOf<ActionPlugin>(KillFeature(values)) })

    @Test
    fun `the first configuration of the feature keeps VoLTE off on its SIM only`() = runTest {
        val held = held(mapOf(0 to "01", 1 to "02"))

        assertThat(held.heldOff(0)).isTrue()
        assertThat(held.heldOff(1)).isFalse()
    }

    @Test
    fun `a feature that enforces nothing, or is unknown, does not hold VoLTE off`() = runTest {
        assertThat(held(mapOf(0 to "00")).heldOff(0)).isFalse()
        assertThat(held(emptyMap()).heldOff(0)).isFalse()
        assertThat(VoiceGuardModule.userVolteOff(Provider { emptySet() }).heldOff(0)).isFalse()
    }
}
