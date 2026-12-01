package dev.nightjar.mast.ui.protect.shield

import android.content.Context
import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.core.api.feature.FeatureDescriptor
import dev.nightjar.mast.core.api.feature.FeatureDescriptorSource
import dev.nightjar.mast.core.api.read.AllowedNow
import dev.nightjar.mast.core.api.read.AppliedRow
import dev.nightjar.mast.core.api.read.AppliedState
import dev.nightjar.mast.core.api.read.ChangeEntry
import dev.nightjar.mast.core.api.read.ChangeLog
import dev.nightjar.mast.core.api.read.HeldReason
import dev.nightjar.mast.core.api.read.JournalReadModel
import dev.nightjar.mast.core.api.read.ProtectionState
import dev.nightjar.mast.core.api.read.ProtectionStateReader
import dev.nightjar.mast.core.api.read.TimeSpan
import dev.nightjar.mast.core.api.service.control.RestorePreviewItem
import dev.nightjar.mast.dal.api.plugin.SimSlot
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/** Failed sources of the shield sheet, and the per-SIM states from the journal rows. */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "en-rGB")
class ShieldReadStateTest {
    private val context: Context = RuntimeEnvironment.getApplication()

    @Before
    fun setUp() {
        Dispatchers.setMain(UnconfinedTestDispatcher())
    }

    @After
    fun tearDown() {
        Dispatchers.resetMain()
    }

    private val noState = object : ProtectionStateReader {
        override fun state(): Flow<ProtectionState> = flow { throw IllegalStateException("service gone") }
    }

    private class Journal(
        private val applied: Flow<List<AppliedRow>>,
        private val last: Flow<List<ChangeEntry>> = flowOf(emptyList()),
    ) : JournalReadModel {
        override fun appliedNow(): Flow<List<AppliedRow>> = applied
        override fun allowedNow(): Flow<AllowedNow> = flowOf(AllowedNow(rows = emptyList()))
        override fun changeLog(limit: Int): Flow<ChangeLog> = flowOf(ChangeLog(entries = emptyList()))
        override fun changesIn(span: TimeSpan): Flow<List<ChangeEntry>> = flowOf(emptyList())
        override fun lastChangesOf(featureId: String, limit: Int): Flow<List<ChangeEntry>> = last
    }

    private fun row(sim: Int?, state: AppliedState, readback: Long? = null, held: HeldReason? = null, failure: String? = null) =
        AppliedRow(
            featureId = "block_2g",
            sim = sim?.let(::SimSlot),
            state = state,
            sinceMs = 1L,
            readbackMs = readback,
            heldReason = held,
            failureReason = failure,
        )

    @Test
    fun `a feature list that fails to read says not readable, not unknown feature`() = runTest {
        val broken = object : FeatureDescriptorSource {
            override suspend fun descriptors(): List<FeatureDescriptor> = throw IllegalStateException("asset broken")
        }
        val vm = ShieldSheetViewModel(null, broken)
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { vm.uiState.collect {} }
        vm.show("custom_feature_without_key", null)
        assertThat(vm.uiState.first { it !is ShieldSheetUiState.Loading })
            .isEqualTo(ShieldSheetUiState.NotReadable("custom_feature_without_key"))
    }

    @Test
    fun `failed state, journal and history sources are flagged on the ready sheet`() = runTest {
        val journal = Journal(
            applied = flow { throw IllegalStateException("db closed") },
            last = flow { throw IllegalStateException("db closed") },
        )
        val vm = ShieldSheetViewModel(noState, null, journal = journal)
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { vm.uiState.collect {} }
        vm.show("block_2g", null)
        val ready = vm.uiState.first { it is ShieldSheetUiState.Ready && it.appliedUnreadable } as ShieldSheetUiState.Ready
        assertThat(ready.stateUnreadable).isTrue()
        assertThat(ready.lastChangesUnreadable).isTrue()
        assertThat(ready.applied).isEmpty()
    }

    @Test
    fun `the ready sheet carries only the journal rows of its feature`() = runTest {
        val other = AppliedRow("block_3g", SimSlot(0), AppliedState.APPLIED, 1L, readbackMs = 2L)
        val mine = row(0, AppliedState.APPLIED, readback = 5L)
        val vm = ShieldSheetViewModel(null, null, journal = Journal(flowOf(listOf(other, mine))))
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { vm.uiState.collect {} }
        vm.show("block_2g", null)
        val ready = vm.uiState.first { it is ShieldSheetUiState.Ready && it.applied.isNotEmpty() } as ShieldSheetUiState.Ready
        assertThat(ready.applied).containsExactly(mine)
        assertThat(ready.appliedUnreadable).isFalse()
    }

    @Test
    fun `each SIM gets one row with its state word`() {
        val rows = listOf(
            row(0, AppliedState.APPLIED, readback = 120_000L),
            row(1, AppliedState.HELD, held = HeldReason.CALL_ACTIVE),
        )
        val states = simStatesOf(context, rows, listOf(1, 2))
        assertThat(states.rows.map { it.title to it.value }).containsExactly("SIM 1" to "Applied", "SIM 2" to "Waiting").inOrder()
        assertThat(states.rows[1].detail).isEqualTo("Call active")
        assertThat(states.restartLine).isNull()
    }

    @Test
    fun `a row for the whole phone counts for every SIM`() {
        val states = simStatesOf(context, listOf(row(null, AppliedState.APPLIED, readback = 0L)), listOf(1, 2))
        assertThat(states.rows.map { it.title }).containsExactly("SIM 1", "SIM 2").inOrder()
        assertThat(simStatesOf(context, listOf(row(null, AppliedState.APPLIED, readback = 0L)), emptyList()).rows.single().title)
            .isEqualTo("All SIMs")
    }

    @Test
    fun `a change that needs a modem restart says so and names the SIM`() {
        val rows = listOf(
            row(0, AppliedState.APPLIED, readback = 0L),
            row(1, AppliedState.HELD, held = HeldReason.NEEDS_MODEM_RESTART),
        )
        val states = simStatesOf(context, rows, listOf(1, 2))
        assertThat(states.rows[1].value).isEqualTo("After modem restart")
        assertThat(states.rows[1].pending).isTrue()
        assertThat(states.restartLine).isEqualTo("SIM 2 applies after a modem restart.")
        val both = simStatesOf(
            context,
            listOf(row(0, AppliedState.HELD, held = HeldReason.NEEDS_MODEM_RESTART), rows[1]),
            listOf(1, 2),
        )
        assertThat(both.restartLine).isEqualTo("SIM 1 and SIM 2 apply after a modem restart.")
    }

    @Test
    fun `paused and failed rows carry their cause`() {
        val states = simStatesOf(
            context,
            listOf(row(0, AppliedState.PAUSED), row(1, AppliedState.FAILED, failure = "readback_mismatch")),
            listOf(1, 2),
        )
        assertThat(states.rows[0].value).isEqualTo("Paused")
        assertThat(states.rows[1].value).isEqualTo("Failed")
        assertThat(states.rows[1].detail).isEqualTo("Write failed (read-back differs)")
    }

    @Test
    fun `a SIM row shows its carrier name and falls back to the SIM number`() {
        val rows = listOf(row(0, AppliedState.APPLIED, readback = 0L), row(1, AppliedState.APPLIED, readback = 0L))
        val named = simStatesOf(context, rows, listOf(1, 2), mapOf(0 to "Carrier A"))
        assertThat(named.rows.map { it.title }).containsExactly("Carrier A", "SIM 2").inOrder()
        val same = simStatesOf(context, rows, listOf(1, 2), mapOf(0 to "Carrier A", 1 to "Carrier A"))
        assertThat(same.rows.map { it.title }).containsExactly("Carrier A \u00b7 SIM 1", "Carrier A \u00b7 SIM 2").inOrder()
    }

    private fun preview(simIndex: Int?, stock: String?, saved: Boolean = true) =
        RestorePreviewItem("block_2g", "net_mask", simIndex, "01", "00", saved, "toggle", "on", stock)

    @Test
    fun `the stock value is the one the journal saved and is never invented`() {
        assertThat(stockKeyOf(listOf(preview(0, "off")), "block_2g", 0)).isEqualTo("off")
        // The row of the chosen SIM wins over another SIM.
        assertThat(stockKeyOf(listOf(preview(0, "off"), preview(1, "on")), "block_2g", 1)).isEqualTo("on")
        // No saved value, no word, no row, or another feature: no stock value.
        assertThat(stockKeyOf(listOf(preview(0, "off", saved = false)), "block_2g", 0)).isNull()
        assertThat(stockKeyOf(listOf(preview(0, null)), "block_2g", 0)).isNull()
        assertThat(stockKeyOf(emptyList(), "block_2g", 0)).isNull()
        assertThat(stockKeyOf(listOf(preview(0, "off")), "other", 0)).isNull()
    }

    @Test
    fun `no rows give no SIM states`() {
        assertThat(simStatesOf(context, emptyList(), listOf(1, 2)).rows).isEmpty()
    }

    @Test
    fun `the level default line groups the levels by value`() {
        val names = { level: dev.nightjar.mast.core.api.model.policy.Level ->
            when (level) {
                dev.nightjar.mast.core.api.model.policy.Level.WATCH -> "Detect"
                dev.nightjar.mast.core.api.model.policy.Level.GUARD -> "Prevent"
                dev.nightjar.mast.core.api.model.policy.Level.LOCKDOWN -> "Lockdown"
            }
        }
        val defaults = listOf(
            dev.nightjar.mast.core.api.model.policy.Level.WATCH to false,
            dev.nightjar.mast.core.api.model.policy.Level.GUARD to true,
            dev.nightjar.mast.core.api.model.policy.Level.LOCKDOWN to true,
        )
        assertThat(levelDefaultLineOf(context, defaults, names)).isEqualTo("Level default: On at Prevent and Lockdown, Off at Detect.")
        assertThat(levelDefaultLineOf(context, emptyList(), names)).isNull()
    }
}
