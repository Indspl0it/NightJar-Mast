package dev.nightjar.mast.app.wiring.policy3

import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.core.api.service.control.DriftReport
import dev.nightjar.mast.core.api.service.control.ReconcileReason
import dev.nightjar.mast.core.api.service.control.ReconcilerApi
import dev.nightjar.mast.dal.api.plugin.SimSlot
import dev.nightjar.mast.policy.reconcile.diff.DriftKey
import dev.nightjar.mast.policy.reconcile.diff.DriftLedger
import dev.nightjar.mast.policy.reconcile.diff.DriftSnapshot
import dev.nightjar.mast.policy.reconcile.diff.DriftStateStore
import dev.nightjar.mast.ui.protect.shield.HeldFeature
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import org.junit.Test

class LedgerDriftHoldsTest {
    private class MemoryStore : DriftStateStore {
        var snapshot: DriftSnapshot? = null

        override suspend fun load(): DriftSnapshot? = snapshot

        override suspend fun save(snapshot: DriftSnapshot) {
            this.snapshot = snapshot
        }
    }

    private class RecordingReconciler : ReconcilerApi {
        val runs = mutableListOf<ReconcileReason>()

        override fun requestRun(reason: ReconcileReason) {
            runs += reason
        }

        override fun drift(): Flow<DriftReport> = emptyFlow()
    }

    private val ledger = DriftLedger(MemoryStore())
    private val reconciler = RecordingReconciler()
    private val holds = LedgerDriftHolds(ledger, { reconciler })

    // A hold with no reason: not a hold of the signal self-heal.
    private suspend fun hold(featureId: String, sim: SimSlot) {
        ledger.hold(featureId, sim, 1_000L, reason = null)
    }

    @Test
    fun `resume releases the feature on every SIM and asks for a reconcile run`() = runTest {
        hold("esim_change_confirm", SimSlot(0))
        hold("esim_change_confirm", SimSlot(1))
        hold("block_2g", SimSlot(0))

        assertThat(holds.held.first()).contains(HeldFeature("esim_change_confirm", SimSlot(1)))
        holds.resume("esim_change_confirm")

        assertThat(ledger.holds.value).containsExactly(DriftKey("block_2g", SimSlot(0)))
        assertThat(reconciler.runs).containsExactly(ReconcileReason.POLICY_CHANGED)
    }

    @Test
    fun `resume ends the pause after a signal loss and asks for a run`() = runTest {
        ledger.hold("block_2g", SimSlot(0), 1_000L)

        holds.resume("block_2g")

        assertThat(ledger.holds.value).isEmpty()
        assertThat(reconciler.runs).containsExactly(ReconcileReason.POLICY_CHANGED)
    }

    @Test
    fun `the migration releases only the hook policy features`() = runTest {
        hold("esim_change_confirm", SimSlot(1))
        hold("block_2g", SimSlot(0))

        val released = LedgerDriftHolds.releaseAll(ledger, DriftHoldWiringModule.HOOK_POLICY_FEATURES)

        assertThat(released).isEqualTo(1)
        assertThat(ledger.holds.value).containsExactly(DriftKey("block_2g", SimSlot(0)))
    }

    @Test
    fun `resume of a feature that is not held asks for no run`() = runTest {
        holds.resume("esim_change_confirm")

        assertThat(reconciler.runs).isEmpty()
    }

    @Test
    fun `release of one row ends the pause of that SIM and of the whole phone only`() = runTest {
        hold("volte_vowifi_kill", SimSlot(0))
        hold("volte_vowifi_kill", SimSlot(1))
        hold("volte_vowifi_kill", SimSlot.DEVICE)
        hold("telemetry_firewall", SimSlot(0))

        val released = holds.release("volte_vowifi_kill", SimSlot(0))

        assertThat(released).isEqualTo(2)
        assertThat(ledger.isHeld("volte_vowifi_kill", SimSlot(0))).isFalse()
        assertThat(ledger.holds.value).containsExactly(
            DriftKey("volte_vowifi_kill", SimSlot(1)),
            DriftKey("telemetry_firewall", SimSlot(0)),
        )
        // The caller asks for the run: release alone starts none.
        assertThat(reconciler.runs).isEmpty()
    }

    @Test
    fun `release with no SIM ends every pause of the feature`() = runTest {
        hold("volte_vowifi_kill", SimSlot(0))
        hold("volte_vowifi_kill", SimSlot(1))

        assertThat(holds.release("volte_vowifi_kill", null)).isEqualTo(2)
        assertThat(ledger.holds.value).isEmpty()
    }
}
