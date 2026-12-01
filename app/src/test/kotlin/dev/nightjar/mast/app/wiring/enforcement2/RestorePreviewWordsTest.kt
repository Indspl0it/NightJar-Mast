package dev.nightjar.mast.app.wiring.enforcement2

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
import dev.nightjar.mast.core.api.service.control.RestorePreviewItem
import dev.nightjar.mast.dal.api.plugin.CORE_API_LEVEL
import dev.nightjar.mast.dal.api.plugin.PluginMeta
import dev.nightjar.mast.dal.api.plugin.TxnId
import dev.nightjar.mast.policy.reconcile.diff.DesiredEncoder
import kotlinx.coroutines.test.runTest
import org.junit.Test

class RestorePreviewWordsTest {
    private class Action(override val featureId: String) : ActionPlugin {
        override val meta = PluginMeta(featureId, 1, CORE_API_LEVEL..CORE_API_LEVEL, emptySet(), emptySet())
        override val signallingCost = false
        override suspend fun changeKind(desired: DesiredState): ChangeKind = ChangeKind("test")
        override suspend fun observe(target: Target): ActualState = ActualState.unknown(target)
        override suspend fun plan(desired: DesiredState, actual: ActualState): PlanOutcome = error("never called")
        override suspend fun preflight(plan: Plan): PreflightResult = error("never called")
        override suspend fun apply(plan: Plan, txn: TxnId): ApplyResult = error("never called")
        override suspend fun verify(plan: Plan): VerifyResult = error("never called")
        override suspend fun revert(record: JournalRecord): RevertResult = error("never called")
    }

    /** The feature value model of the test: "on" is 01, "off" is 00. Another feature takes no value. */
    private val encoder = DesiredEncoder { action, entry ->
        if (action.featureId != "toggle") return@DesiredEncoder null
        when (entry.value) {
            "on" -> "01"
            "off" -> "00"
            else -> null
        }
    }

    private fun item(feature: String, current: String?, stock: String?) =
        RestorePreviewItem(feature, "target", 0, current, stock, stockSaved = true, actionId = feature)

    @Test
    fun `values that the feature model knows get their words`() = runTest {
        val actions = listOf(Action("toggle"))
        val on = RestorePreviewWords.decorate(item("toggle", "01", "00"), actions, encoder)
        assertThat(on.currentKey).isEqualTo("on")
        assertThat(on.stockKey).isEqualTo("off")
    }

    @Test
    fun `a value that is neither on nor off, an unknown action or a feature without a model gets no word`() = runTest {
        val actions = listOf(Action("toggle"), Action("bands"))
        val custom = RestorePreviewWords.decorate(item("toggle", "07", "00"), actions, encoder)
        assertThat(custom.currentKey).isNull()
        assertThat(custom.stockKey).isEqualTo("off")
        val noModel = RestorePreviewWords.decorate(item("bands", "0f", "ff"), actions, encoder)
        assertThat(noModel.currentKey).isNull()
        assertThat(noModel.stockKey).isNull()
        val noAction = RestorePreviewWords.decorate(item("gone", "01", "00"), actions, encoder)
        assertThat(noAction).isEqualTo(item("gone", "01", "00"))
    }

    @Test
    fun `an item without a stock value or without a current value keeps no key for it`() = runTest {
        val actions = listOf(Action("toggle"))
        val row = RestorePreviewWords.decorate(item("toggle", null, null), actions, encoder)
        assertThat(row.currentKey).isNull()
        assertThat(row.stockKey).isNull()
    }
}
