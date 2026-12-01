package dev.nightjar.mast.app.wiring.policy3

import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.core.api.action.DesiredState
import dev.nightjar.mast.core.api.action.Target
import dev.nightjar.mast.core.api.model.policy.DesiredStateEntry
import dev.nightjar.mast.dal.api.plugin.SimSlot
import dev.nightjar.mast.dal.api.plugin.TxnId
import dev.nightjar.mast.enforcement.actions.disable_log_upload.DisableLogUploadAction
import dev.nightjar.mast.enforcement.runtime.EnforcementRequest
import dev.nightjar.mast.enforcement.runtime.TransactionOutcome
import dev.nightjar.mast.policy.reconcile.diff.ExecutionResult
import kotlinx.coroutines.test.runTest
import org.junit.Test

class CatalogDesiredEncoderTest {
    private val logUpload = TestAction(DisableLogUploadAction.ID)
    private val otherAction = TestAction(OTHER_ID)
    private val encoder = CatalogDesiredEncoder(
        mapOf(
            DisableLogUploadAction.ID to MechanismEncoding { DisableLogUploadAction.encode(it) },
            OTHER_ID to MechanismEncoding { "01" },
            "broken" to MechanismEncoding { error("bug") },
            "not_hex" to MechanismEncoding { "ON" },
        ),
    )

    private fun entry(feature: String, value: String) = DesiredStateEntry(SimSlot(0), feature, value, "level", 0L)

    @Test
    fun `a feature value is encoded by the action's own mechanism encoding`() {
        assertThat(encoder.encode(logUpload, entry(DisableLogUploadAction.ID, "on"))).isEqualTo("01")
        assertThat(encoder.encode(logUpload, entry(DisableLogUploadAction.ID, "off"))).isEqualTo("00")
        assertThat(encoder.encode(otherAction, entry(OTHER_ID, "on"))).isEqualTo("01")
    }

    @Test
    fun `a value that the encoding cannot encode is refused`() {
        assertThat(encoder.encode(logUpload, entry(DisableLogUploadAction.ID, "suggest"))).isNull()
        assertThat(encoder.encode(logUpload, entry(DisableLogUploadAction.ID, "mode:strict"))).isNull()
    }

    @Test
    fun `values that produce no plan are refused`() {
        listOf("suspended:emergency", "unavailable:ctl.nv.write:unavailable", "held:01", "", "on ").forEach {
            assertThat(encoder.encode(logUpload, entry(DisableLogUploadAction.ID, it))).isNull()
        }
    }

    @Test
    fun `an action without an encoding is refused and no bytes are guessed`() {
        val block = TestAction("block_2g")
        assertThat(encoder.encode(block, entry("block_2g", "on"))).isNull()
    }

    @Test
    fun `an entry for another feature is refused`() {
        assertThat(encoder.encode(logUpload, entry(OTHER_ID, "on"))).isNull()
    }

    @Test
    fun `a failing encoding or a value that is not canonical is refused`() {
        assertThat(encoder.encode(TestAction("broken"), entry("broken", "on"))).isNull()
        assertThat(encoder.encode(TestAction("not_hex"), entry("not_hex", "on"))).isNull()
    }

    @Test
    fun `each runtime outcome maps to one reconciler result and the request carries the trigger`() = runTest {
        val txn = TxnId(5)
        val outcomes = listOf(
            TransactionOutcome.NoChange to ExecutionResult.NoChange,
            TransactionOutcome.NotStarted("no") to ExecutionResult.NotStarted("no"),
            TransactionOutcome.Aborted(txn, "refused") to ExecutionResult.Aborted("refused"),
            TransactionOutcome.Committed(txn, "01") to ExecutionResult.Committed,
            TransactionOutcome.Failed(txn, "readback_mismatch") to
                ExecutionResult.Failed("readback_mismatch"),
            TransactionOutcome.Unresolved(txn, "open") to ExecutionResult.Failed("open"),
        )
        for ((outcome, expected) in outcomes) {
            assertThat(RuntimePlanExecutor.resultOf(outcome)).isEqualTo(expected)
        }

        val requests = mutableListOf<EnforcementRequest>()
        val executor = RuntimePlanExecutor { request ->
            requests += request
            TransactionOutcome.NoChange
        }
        val desired = DesiredState(Target(DisableLogUploadAction.ID, SimSlot(0)), "01", "level")
        executor.execute(logUpload, desired, "reconcile:timer")
        assertThat(requests.single()).isEqualTo(EnforcementRequest(logUpload, desired, "reconcile:timer"))
    }

    private companion object {
        const val OTHER_ID = "other_feature"
    }
}
