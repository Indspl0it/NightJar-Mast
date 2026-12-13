package dev.nightjar.mast.ui.protect.shield

import android.content.Context
import app.cash.turbine.test
import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.core.api.feature.FeatureDescriptor
import dev.nightjar.mast.core.api.feature.FeatureDescriptorSource
import dev.nightjar.mast.core.api.feature.FeatureDescriptorYaml
import dev.nightjar.mast.core.api.read.AllowedNow
import dev.nightjar.mast.core.api.read.AppliedRow
import dev.nightjar.mast.core.api.read.AppliedState
import dev.nightjar.mast.core.api.read.ChangeEntry
import dev.nightjar.mast.core.api.read.ChangeLog
import dev.nightjar.mast.core.api.read.ChangeOutcome
import dev.nightjar.mast.core.api.read.ChangeSource
import dev.nightjar.mast.core.api.read.Coverage
import dev.nightjar.mast.core.api.read.HealthFeed
import dev.nightjar.mast.core.api.read.HealthStatus
import dev.nightjar.mast.core.api.read.HeldReason
import dev.nightjar.mast.core.api.read.JournalReadModel
import dev.nightjar.mast.core.api.read.ModemRestart
import dev.nightjar.mast.core.api.read.MonitoringState
import dev.nightjar.mast.core.api.read.ProtectionState
import dev.nightjar.mast.core.api.read.ProtectionStateReader
import dev.nightjar.mast.core.api.read.ShieldState
import dev.nightjar.mast.core.api.read.SourceState
import dev.nightjar.mast.core.api.read.TimeSpan
import dev.nightjar.mast.core.api.feature.StringRef
import dev.nightjar.mast.ui.protect.R
import dev.nightjar.mast.ui.protect.home.vm.ShieldAvailability
import java.time.LocalDate
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.filterIsInstance
import kotlinx.coroutines.flow.flowOf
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

/**
 * A modem setting that takes effect at the next modem start: the sheet says so after a change, offers the modem
 * restart, and stops saying so at the next modem restart event. An absent setting says why.
 */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "en-rGB")
class ShieldRestartPendingTest {
    private val context: Context = RuntimeEnvironment.getApplication()

    @Before
    fun setUp() {
        Dispatchers.setMain(UnconfinedTestDispatcher())
    }

    @After
    fun tearDown() {
        Dispatchers.resetMain()
    }

    private fun change(readbackMs: Long?, outcome: ChangeOutcome = ChangeOutcome.READ_BACK) = ChangeEntry(
        atMs = readbackMs ?: 1L,
        featureId = FEATURE,
        toValue = "00",
        source = ChangeSource.YOU,
        outcome = outcome,
        readbackMs = readbackMs,
        failureReason = if (outcome == ChangeOutcome.FAILED) "apply_failed" else null,
    )

    @Test
    fun `a change read back after the modem came up waits for a restart`() {
        assertThat(restartPendingOf(listOf(change(readbackMs = 200L)), modemStartedMs = 100L)).isTrue()
    }

    @Test
    fun `a change read back before the modem came up runs already`() {
        assertThat(restartPendingOf(listOf(change(readbackMs = 50L)), modemStartedMs = 100L)).isFalse()
    }

    @Test
    fun `an unknown modem start or no read-back claims nothing`() {
        assertThat(restartPendingOf(listOf(change(readbackMs = 200L)), modemStartedMs = null)).isFalse()
        assertThat(restartPendingOf(emptyList(), modemStartedMs = 100L)).isFalse()
        assertThat(restartPendingOf(listOf(change(readbackMs = null, outcome = ChangeOutcome.FAILED)), modemStartedMs = 100L))
            .isFalse()
    }

    @Test
    fun `the newest read-back change decides, a newer failed one does not`() {
        val changes = listOf(change(readbackMs = null, outcome = ChangeOutcome.FAILED), change(readbackMs = 200L))
        assertThat(restartPendingOf(changes, modemStartedMs = 100L)).isTrue()
    }

    @Test
    fun `a change back to stock with no live row gets one row with the restart line`() {
        val states = withPendingRestart(context, ShieldSimStates(emptyList(), null), restartPending = true)
        val all = context.getString(R.string.protect_all_sims)
        assertThat(states.rows.map { it.title to it.value })
            .containsExactly(all to context.getString(R.string.shield_sim_after_restart))
        assertThat(states.rows.single().pending).isTrue()
        assertThat(states.restartLine).isEqualTo(context.getString(R.string.shield_restart_line_many, all))
    }

    @Test
    fun `live rows and a setting that runs already stay as they are`() {
        val rows = simStatesOf(
            context,
            listOf(AppliedRow(FEATURE, null, AppliedState.HELD, 1L, heldReason = HeldReason.NEEDS_MODEM_RESTART)),
            listOf(1),
        )
        assertThat(withPendingRestart(context, rows, restartPending = true)).isEqualTo(rows)
        val none = ShieldSimStates(emptyList(), null)
        assertThat(withPendingRestart(context, none, restartPending = false)).isEqualTo(none)
    }

    @Test
    fun `the pending restart ends at the next modem restart event`() = runTest {
        val restarts = MutableStateFlow(listOf(ModemRestart(atMs = 90L, durationMs = 10L)))
        val vm = ShieldSheetViewModel(
            reader = reader(available = true),
            descriptorSource = descriptors(restart = true),
            journal = Journal(last = flowOf(listOf(change(readbackMs = 200L)))),
            health = Health(restarts),
            bootMs = { 10L },
        )
        vm.uiState.filterIsInstance<ShieldSheetUiState.Ready>().test {
            vm.show(FEATURE, null)
            var ready = awaitItem()
            while (!ready.restartPending) ready = awaitItem()
            assertThat(ready.restartRequired).isTrue()
            // The modem restarts: it is back at 310, after the change.
            restarts.value = restarts.value + ModemRestart(atMs = 300L, durationMs = 10L)
            while (ready.restartPending) ready = awaitItem()
            assertThat(ready.restartPending).isFalse()
            cancelAndIgnoreRemainingEvents()
        }
    }

    @Test
    fun `a setting without the restart need never waits for one`() = runTest {
        val vm = ShieldSheetViewModel(
            reader = reader(available = true),
            descriptorSource = descriptors(restart = false),
            journal = Journal(last = flowOf(listOf(change(readbackMs = 200L)))),
            health = Health(MutableStateFlow(emptyList())),
            bootMs = { 10L },
        )
        vm.uiState.filterIsInstance<ShieldSheetUiState.Ready>().test {
            vm.show(FEATURE, null)
            var ready = awaitItem()
            while (ready.lastChanges.isEmpty()) ready = awaitItem()
            assertThat(ready.restartPending).isFalse()
            cancelAndIgnoreRemainingEvents()
        }
    }

    @Test
    fun `an absent setting carries the reason of the descriptor`() = runTest {
        val vm = ShieldSheetViewModel(reader = reader(available = false), descriptorSource = descriptors(restart = true))
        vm.uiState.filterIsInstance<ShieldSheetUiState.Ready>().test {
            vm.show(FEATURE, null)
            var ready = awaitItem()
            while (ready.availability != ShieldAvailability.NOT_ON_THIS_PHONE) ready = awaitItem()
            assertThat(ready.honestLimit).isEqualTo(StringRef("@string/test_limit"))
            assertThat(ready.home).isNull()
            cancelAndIgnoreRemainingEvents()
        }
    }

    private fun reader(available: Boolean) = object : ProtectionStateReader {
        override fun state(): Flow<ProtectionState> = flowOf(
            ProtectionState(
                policies = emptyList(),
                shields = listOf(ShieldState(FEATURE, enabled = false, available = available)),
                updatedMs = 1L,
            ),
        )
    }

    private fun descriptors(restart: Boolean) = object : FeatureDescriptorSource {
        override suspend fun descriptors(): List<FeatureDescriptor> = listOf(
            FeatureDescriptorYaml.decode(
                """
                id: $FEATURE
                kind: enforcement
                category: nv_hardening
                title: "@string/test_title"
                summary: "@string/test_summary"
                requires:
                  all: [ctl.nv.write, ctl.backup.partitions]
                min_install_level: L1
                status: feasible
                per_sim: false
                cost:
                  text: "@string/test_cost"
                  impact: none
                revert:
                  type: automatic
                  text: "@string/test_revert"
                restart_required: $restart
                presets:
                  watch: "off"
                  guard: "off"
                  lockdown: "off"
                shield:
                  visible: true
                  group: modem_hardening
                  order: 10
                action_ids: [$FEATURE]
                safety_radio_write: true
                honest_limit: "@string/test_limit"
                """.trimIndent(),
            ),
        )
    }

    private class Journal(private val last: Flow<List<ChangeEntry>>) : JournalReadModel {
        override fun appliedNow(): Flow<List<AppliedRow>> = flowOf(emptyList())
        override fun allowedNow(): Flow<AllowedNow> = flowOf(AllowedNow(rows = emptyList()))
        override fun changeLog(limit: Int): Flow<ChangeLog> = flowOf(ChangeLog(entries = emptyList()))
        override fun changesIn(span: TimeSpan): Flow<List<ChangeEntry>> = flowOf(emptyList())
        override fun lastChangesOf(featureId: String, limit: Int): Flow<List<ChangeEntry>> = last
    }

    private class Health(private val restarts: Flow<List<ModemRestart>>) : HealthFeed {
        override fun health(): Flow<HealthStatus> = kotlinx.coroutines.flow.flow {
            restarts.collect { list ->
                emit(
                    HealthStatus(
                        monitoring = MonitoringState.STARTING,
                        bridge = SourceState.LIVE,
                        modemData = SourceState.LIVE,
                        restarts = list,
                        updatedMs = 1L,
                    ),
                )
            }
        }

        override fun coverage(from: LocalDate, to: LocalDate): Flow<Coverage> = emptyFlow()
    }

    private companion object {
        const val FEATURE = "reject_backoff"
    }
}
