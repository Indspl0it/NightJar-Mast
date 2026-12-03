package dev.nightjar.mast.ui.protect.home

import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.core.api.feature.FeatureCategory
import dev.nightjar.mast.core.api.model.policy.DesiredStateEntry
import dev.nightjar.mast.core.api.read.AllowState
import dev.nightjar.mast.core.api.read.AllowedNow
import dev.nightjar.mast.core.api.read.AllowedRow
import dev.nightjar.mast.core.api.read.AppliedRow
import dev.nightjar.mast.core.api.read.AppliedState
import dev.nightjar.mast.core.api.read.ChangeEntry
import dev.nightjar.mast.core.api.read.ChangeLog
import dev.nightjar.mast.core.api.read.HeldReason
import dev.nightjar.mast.core.api.read.JournalReadModel
import dev.nightjar.mast.core.api.read.RadioGeneration
import dev.nightjar.mast.core.api.read.RadioLive
import dev.nightjar.mast.core.api.read.RadioLiveFeed
import dev.nightjar.mast.core.api.model.entity.CellSample
import dev.nightjar.mast.core.api.read.TimeSpan
import dev.nightjar.mast.core.api.read.WifiCallingMode
import dev.nightjar.mast.core.api.service.control.ReconcileReason
import dev.nightjar.mast.core.api.service.control.ReconcilerApi
import dev.nightjar.mast.core.api.service.control.RestartActions
import dev.nightjar.mast.core.api.service.control.RestartOutcome
import dev.nightjar.mast.dal.api.plugin.SimSlot
import dev.nightjar.mast.ui.design.chart.core.ChartNetworkType
import dev.nightjar.mast.ui.design.component.protect.RadioAllowance
import dev.nightjar.mast.ui.protect.home.ui.allowedMatrixRows
import dev.nightjar.mast.ui.protect.home.vm.ProtectModemLogsSource
import dev.nightjar.mast.ui.protect.home.vm.ProtectNotice
import dev.nightjar.mast.ui.protect.home.vm.ProtectReadPart
import dev.nightjar.mast.ui.protect.home.vm.ProtectViewModel
import dev.nightjar.mast.ui.protect.home.vm.ShieldAvailability
import dev.nightjar.mast.ui.protect.home.vm.ShieldCategoryKey
import dev.nightjar.mast.ui.protect.home.vm.ShieldItem
import dev.nightjar.mast.ui.protect.home.vm.ShieldValue
import dev.nightjar.mast.ui.protect.home.vm.StockSnapshotFeed
import dev.nightjar.mast.ui.protect.home.vm.StockSnapshotState
import dev.nightjar.mast.ui.protect.home.vm.StockSnapshotView
import dev.nightjar.mast.ui.protect.home.vm.appliedItems
import dev.nightjar.mast.ui.protect.home.vm.attackChoice
import dev.nightjar.mast.ui.protect.home.vm.categoryOf
import dev.nightjar.mast.ui.protect.home.vm.connectedGeneration
import dev.nightjar.mast.ui.protect.home.vm.restartNotice
import dev.nightjar.mast.ui.protect.home.vm.withValues
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Before
import org.junit.Test
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import java.util.concurrent.atomic.AtomicInteger
import nightjar.contract.v1.NetType

/** The pure rules and the model of the new Protect screen: allowed matrix, applied rows, restart, resume. */
@OptIn(ExperimentalCoroutinesApi::class)
class ProtectHomeModelTest {
    private val clock = Clock.fixed(Instant.parse("2026-11-30T10:00:00Z"), ZoneOffset.UTC)

    @Before
    fun setUp() {
        Dispatchers.setMain(UnconfinedTestDispatcher())
    }

    @After
    fun tearDown() {
        Dispatchers.resetMain()
    }

    private class StubJournal(
        applied: List<AppliedRow> = emptyList(),
        allowed: AllowedNow = AllowedNow(rows = emptyList()),
    ) : JournalReadModel {
        val appliedFlow = MutableStateFlow(applied)
        val allowedFlow = MutableStateFlow(allowed)
        override fun appliedNow(): Flow<List<AppliedRow>> = appliedFlow
        override fun allowedNow(): Flow<AllowedNow> = allowedFlow
        override fun changeLog(limit: Int): Flow<ChangeLog> = flowOf(ChangeLog(entries = emptyList()))
        override fun changesIn(span: TimeSpan): Flow<List<ChangeEntry>> = flowOf(emptyList())
        override fun lastChangesOf(featureId: String, limit: Int): Flow<List<ChangeEntry>> = flowOf(emptyList())
    }

    private class StubRestarts(private val outcome: RestartOutcome, private val gate: CompletableDeferred<Unit>? = null) :
        RestartActions {
        val modemCalls = AtomicInteger()
        override suspend fun restartModem(): RestartOutcome {
            modemCalls.incrementAndGet()
            gate?.await()
            return outcome
        }

        override suspend fun restartPhoneProcess(): RestartOutcome = outcome
    }

    private class StubReconciler : ReconcilerApi {
        val reasons = mutableListOf<ReconcileReason>()
        override fun requestRun(reason: ReconcileReason) {
            reasons += reason
        }

        override fun drift() = flowOf<dev.nightjar.mast.core.api.service.control.DriftReport>()
    }

    private class StubRadio(initial: Map<SimSlot, RadioLive> = emptyMap()) : RadioLiveFeed {
        val live = MutableStateFlow(initial)
        override fun live(sim: SimSlot): Flow<RadioLive> =
            live.map { it[sim] ?: RadioLive(sim = sim, updatedMs = 0, stale = true) }

        override fun signalHistory(sim: SimSlot, span: TimeSpan): Flow<List<CellSample>> = flowOf(emptyList())
    }

    private fun liveOn(sim: SimSlot, netType: NetType?, stale: Boolean = false) = RadioLive(
        sim = sim,
        serving = netType?.let { CellSample(tsMs = 1, sim = sim, netType = it, screenOn = true) },
        updatedMs = 1,
        stale = stale,
    )

    private fun TestScope.model(
        journal: JournalReadModel? = null,
        restarts: RestartActions? = null,
        reconciler: ReconcilerApi? = null,
        radio: RadioLiveFeed? = null,
        snapshots: StockSnapshotFeed? = null,
        modemLogs: ProtectModemLogsSource? = null,
    ) = ProtectViewModel(
        modemLogs = modemLogs,
        reader = null,
        descriptorSource = null,
        clock = clock,
        journal = journal,
        restarts = restarts,
        reconciler = reconciler,
        radio = radio,
        snapshots = snapshots,
    ).also { vm ->
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { vm.uiState.collect {} }
    }

    private fun held(reason: HeldReason) = AppliedRow(
        featureId = "block_2g",
        state = AppliedState.HELD,
        sinceMs = 1,
        heldReason = reason,
    )

    @Test
    fun `matrix maps each generation and never reads an unknown one as allowed`() {
        val rows = allowedMatrixRows(
            allowed = AllowedNow(
                rows = listOf(
                    AllowedRow(
                        sim = SimSlot(1),
                        generations = mapOf(RadioGeneration.G5 to AllowState.ALLOWED, RadioGeneration.G2 to AllowState.BLOCKED),
                        requireEncryption = true,
                        wifiCalling = WifiCallingMode.FAMILIAR_ONLY,
                    ),
                    AllowedRow(sim = SimSlot(0), generations = emptyMap()),
                ),
            ),
            simLabel = { "SIM $it" },
            familiarText = "Familiar",
        )
        assertThat(rows.map { it.label }).containsExactly("SIM 1", "SIM 2").inOrder()
        val second = rows[1]
        assertThat(second.allowance[ChartNetworkType.FiveG]).isEqualTo(RadioAllowance.Allowed)
        assertThat(second.allowance[ChartNetworkType.TwoG]).isEqualTo(RadioAllowance.Blocked)
        assertThat(second.allowance[ChartNetworkType.FourG]).isEqualTo(RadioAllowance.Unknown)
        assertThat(second.locked).isTrue()
        assertThat(second.wifiCalling).isTrue()
        assertThat(second.wifiCallingText).isEqualTo("Familiar")
        val first = rows[0]
        assertThat(first.allowance.values.toSet()).containsExactly(RadioAllowance.Unknown)
        assertThat(first.locked).isTrue()
        assertThat(first.wifiCalling).isNull()
    }

    @Test
    fun `encryption shows the lock when required, the optional word when allowed off, and the lock when unread`() {
        fun row(require: Boolean?) = allowedMatrixRows(
            AllowedNow(rows = listOf(AllowedRow(sim = SimSlot(0), generations = emptyMap(), requireEncryption = require))),
            simLabel = { "SIM $it" },
            familiarText = "Familiar",
            optionalText = "Optional",
        ).single()
        assertThat(row(true).locked).isTrue()
        assertThat(row(true).encryptionText).isNull()
        assertThat(row(false).locked).isFalse()
        assertThat(row(false).encryptionText).isEqualTo("Optional")
        assertThat(row(null).locked).isTrue()
        assertThat(row(null).encryptionText).isNull()
        assertThat(row(null).modemLogsEncrypted).isFalse()
    }

    @Test
    fun `an unread encryption value reads as locked whatever the modem logs say`() {
        fun row(require: Boolean?) = allowedMatrixRows(
            AllowedNow(rows = listOf(AllowedRow(sim = SimSlot(0), generations = emptyMap(), requireEncryption = require))),
            simLabel = { "SIM $it" },
            familiarText = "Familiar",
            optionalText = "Optional",
            logsEncrypted = true,
        ).single()
        assertThat(row(null).modemLogsEncrypted).isFalse()
        assertThat(row(null).locked).isTrue()
        assertThat(row(false).modemLogsEncrypted).isFalse()
        assertThat(row(false).encryptionText).isEqualTo("Optional")
        assertThat(row(true).modemLogsEncrypted).isFalse()
        assertThat(row(true).locked).isTrue()
    }

    @Test
    fun `the modem log state reaches the screen state and a failed source reads as not encrypted`() = runTest {
        val on = model(modemLogs = ProtectModemLogsSource { flowOf(true) })
        assertThat(on.uiState.value.modemLogsEncrypted).isTrue()
        val failing = model(modemLogs = ProtectModemLogsSource { kotlinx.coroutines.flow.flow { throw IllegalStateException("profile") } })
        assertThat(failing.uiState.value.modemLogsEncrypted).isFalse()
    }

    @Test
    fun `wifi calling off reads as off and a level-following mode reads as unknown`() {
        fun wifi(mode: WifiCallingMode?) = allowedMatrixRows(
            AllowedNow(rows = listOf(AllowedRow(sim = SimSlot(0), generations = emptyMap(), wifiCalling = mode))),
            simLabel = { "SIM $it" },
            familiarText = "Familiar",
        ).single().wifiCalling
        assertThat(wifi(WifiCallingMode.OFF)).isFalse()
        assertThat(wifi(WifiCallingMode.EVERY_NETWORK)).isTrue()
        assertThat(wifi(WifiCallingMode.FOLLOW_LEVEL)).isNull()
        assertThat(wifi(null)).isNull()
    }

    @Test
    fun `an attack rule is on for on and auto values, off for off, unknown with no entry`() {
        fun entry(value: String) = DesiredStateEntry(SimSlot.DEVICE, "lockdown_on_attack", value, "override", 1)
        assertThat(attackChoice(listOf(entry("on")), "lockdown_on_attack")).isTrue()
        assertThat(attackChoice(listOf(entry("auto:likely_attack")), "lockdown_on_attack")).isTrue()
        assertThat(attackChoice(listOf(entry("off")), "lockdown_on_attack")).isFalse()
        assertThat(attackChoice(emptyList(), "lockdown_on_attack")).isNull()
        assertThat(attackChoice(listOf(entry("custom")), "lockdown_on_attack")).isNull()
    }

    @Test
    fun `a restart ends with a notice only when it did not run or did not finish`() {
        assertThat(restartNotice(RestartOutcome.DONE)).isNull()
        assertThat(restartNotice(RestartOutcome.ALREADY_RUNNING)).isNull()
        assertThat(restartNotice(RestartOutcome.CALL_ACTIVE)).isEqualTo(ProtectNotice.RESTART_SKIPPED_CALL)
        assertThat(restartNotice(RestartOutcome.FAILED)).isEqualTo(ProtectNotice.RESTART_FAILED)
        assertThat(restartNotice(RestartOutcome.NO_ROOT)).isEqualTo(ProtectNotice.RESTART_FAILED)
        assertThat(restartNotice(RestartOutcome.NOT_FOUND)).isEqualTo(ProtectNotice.RESTART_FAILED)
    }

    @Test
    fun `shield values come from the availability first and then from the user override`() {
        fun item(id: String, availability: ShieldAvailability) = ShieldItem(
            featureId = id, key = null, title = null, summary = null, icon = "shield",
            on = false, availability = availability, blockedThisWeek = 0,
        )
        val items = listOf(
            item("a", ShieldAvailability.AVAILABLE),
            item("b", ShieldAvailability.AVAILABLE),
            item("c", ShieldAvailability.AVAILABLE),
            item("d", ShieldAvailability.NEEDS_LSPOSED),
            item("e", ShieldAvailability.NOT_ON_THIS_PHONE),
            item("f", ShieldAvailability.NOT_AVAILABLE_YET),
        )
        val values = withValues(items, mapOf("a" to "on", "b" to "off", "d" to "on")).associate { it.featureId to it.value }
        assertThat(values["a"]).isEqualTo(ShieldValue.ON)
        assertThat(values["b"]).isEqualTo(ShieldValue.OFF)
        assertThat(values["c"]).isEqualTo(ShieldValue.LEVEL_DEFAULT)
        assertThat(values["d"]).isEqualTo(ShieldValue.NEEDS_LSPOSED)
        assertThat(values["e"]).isEqualTo(ShieldValue.NOT_ON_PHONE)
        assertThat(values["f"]).isEqualTo(ShieldValue.NOT_AVAILABLE)
    }

    @Test
    fun `categories group location, SIM and telemetry shields and send the rest to network`() {
        assertThat(categoryOf(FeatureCategory.LOCATION)).isEqualTo(ShieldCategoryKey.LOCATION)
        assertThat(categoryOf(FeatureCategory.SIM_STK)).isEqualTo(ShieldCategoryKey.CALLS_SIM)
        assertThat(categoryOf(FeatureCategory.TELEMETRY_IMS)).isEqualTo(ShieldCategoryKey.TELEMETRY)
        assertThat(categoryOf(FeatureCategory.CIPHER)).isEqualTo(ShieldCategoryKey.NETWORK)
    }

    @Test
    fun `applied rows keep the order and name the built-in feature`() {
        val rows = listOf(held(HeldReason.CALL_ACTIVE), held(HeldReason.WAITING_FOR_HOOK).copy(featureId = "unknown_feature"))
        val items = appliedItems(rows, emptyList())
        assertThat(items.map { it.featureId }).containsExactly("block_2g", "unknown_feature").inOrder()
        assertThat(items[0].key).isNotNull()
        assertThat(items[1].key).isNull()
    }

    @Test
    fun `live changes and the allowed radio reach the screen state`() = runTest {
        val journal = StubJournal(
            applied = listOf(held(HeldReason.CALL_ACTIVE)),
            allowed = AllowedNow(rows = listOf(AllowedRow(sim = SimSlot(0), generations = emptyMap())), avoidedCells = 2),
        )
        val vm = model(journal = journal)
        val ui = vm.uiState.first { !it.loading && it.applied.isNotEmpty() }
        assertThat(ui.callActive).isTrue()
        assertThat(ui.allowed?.avoidedCells).isEqualTo(2)
        assertThat(ui.rules.untrustedCount).isEqualTo(2)
    }

    @Test
    fun `restart during a call shows the skipped notice and clears the running flag`() = runTest {
        val restarts = StubRestarts(RestartOutcome.CALL_ACTIVE)
        val vm = model(journal = StubJournal(applied = listOf(held(HeldReason.NEEDS_MODEM_RESTART))), restarts = restarts)
        vm.onRestartModem()
        val ui = vm.uiState.first { it.notice != null }
        assertThat(ui.notice).isEqualTo(ProtectNotice.RESTART_SKIPPED_CALL)
        assertThat(ui.restarting).isFalse()
        assertThat(restarts.modemCalls.get()).isEqualTo(1)
    }

    @Test
    fun `a second restart tap while the first runs starts nothing`() = runTest {
        val gate = CompletableDeferred<Unit>()
        val restarts = StubRestarts(RestartOutcome.DONE, gate)
        val vm = model(restarts = restarts)
        vm.onRestartModem()
        assertThat(vm.uiState.first { it.restarting }.restarting).isTrue()
        vm.onRestartModem()
        assertThat(restarts.modemCalls.get()).isEqualTo(1)
        gate.complete(Unit)
        assertThat(vm.uiState.first { !it.restarting }.notice).isNull()
    }

    @Test
    fun `restart with no restart source says the action is not available`() = runTest {
        val vm = model()
        vm.onRestartModem()
        assertThat(vm.uiState.first { it.notice != null }.notice).isEqualTo(ProtectNotice.ACTION_NOT_AVAILABLE_YET)
    }

    @Test
    fun `resume with no hold source still asks the reconciler for a user run`() = runTest {
        val reconciler = StubReconciler()
        val vm = model(reconciler = reconciler)
        vm.onResumePaused("block_2g", SimSlot(0))
        testScheduler.advanceUntilIdle()
        assertThat(reconciler.reasons).containsExactly(ReconcileReason.USER)
    }

    @Test
    fun `connected generation maps the serving network and claims nothing for stale or non-cellular data`() {
        val sim = SimSlot(0)
        assertThat(connectedGeneration(liveOn(sim, NetType.NET_TYPE_NR_NSA))).isEqualTo(RadioGeneration.G5)
        assertThat(connectedGeneration(liveOn(sim, NetType.NET_TYPE_LTE))).isEqualTo(RadioGeneration.G4)
        assertThat(connectedGeneration(liveOn(sim, NetType.NET_TYPE_UMTS))).isEqualTo(RadioGeneration.G3)
        assertThat(connectedGeneration(liveOn(sim, NetType.NET_TYPE_GSM))).isEqualTo(RadioGeneration.G2)
        assertThat(connectedGeneration(liveOn(sim, NetType.NET_TYPE_IWLAN))).isNull()
        assertThat(connectedGeneration(liveOn(sim, null))).isNull()
        assertThat(connectedGeneration(liveOn(sim, NetType.NET_TYPE_LTE, stale = true))).isNull()
    }

    @Test
    fun `matrix marks the connected generation of each SIM only`() {
        val allowed = AllowedNow(
            rows = listOf(
                AllowedRow(SimSlot(0), mapOf(RadioGeneration.G4 to AllowState.ALLOWED)),
                AllowedRow(SimSlot(1), mapOf(RadioGeneration.G4 to AllowState.ALLOWED)),
            ),
        )
        val rows = allowedMatrixRows(allowed, { "SIM $it" }, "familiar", mapOf(0 to RadioGeneration.G4))
        assertThat(rows.map { it.connected }).containsExactly(ChartNetworkType.FourG, null).inOrder()
    }

    @Test
    fun `screen state follows the live network of each SIM in the matrix`() = runTest {
        val sim1 = SimSlot(0)
        val sim2 = SimSlot(1)
        val journal = StubJournal(
            allowed = AllowedNow(
                rows = listOf(
                    AllowedRow(sim1, mapOf(RadioGeneration.G4 to AllowState.ALLOWED)),
                    AllowedRow(sim2, mapOf(RadioGeneration.G5 to AllowState.ALLOWED)),
                ),
            ),
        )
        val radio = StubRadio(mapOf(sim1 to liveOn(sim1, NetType.NET_TYPE_LTE)))
        val vm = model(journal = journal, radio = radio)
        assertThat(vm.uiState.value.connected).containsExactly(0, RadioGeneration.G4)

        radio.live.value = mapOf(
            sim1 to liveOn(sim1, NetType.NET_TYPE_LTE, stale = true),
            sim2 to liveOn(sim2, NetType.NET_TYPE_NR_SA),
        )
        assertThat(vm.uiState.value.connected).containsExactly(1, RadioGeneration.G5)
    }

    @Test
    fun `no live feed gives no connected dot`() = runTest {
        val journal = StubJournal(
            allowed = AllowedNow(rows = listOf(AllowedRow(SimSlot(0), mapOf(RadioGeneration.G4 to AllowState.ALLOWED)))),
        )
        val vm = model(journal = journal)
        assertThat(vm.uiState.value.connected).isEmpty()
    }

    @Test
    fun `the stock snapshot follows its source and is hidden before the first answer`() = runTest {
        val feed = MutableStateFlow<StockSnapshotView?>(null)
        val vm = model(snapshots = StockSnapshotFeed { feed })
        assertThat(vm.uiState.value.snapshot).isNull()

        feed.value = StockSnapshotView(StockSnapshotState.PARTIAL, unreadCount = 2, unsavedChanges = 1)
        assertThat(vm.uiState.value.snapshot).isEqualTo(StockSnapshotView(StockSnapshotState.PARTIAL, unreadCount = 2, unsavedChanges = 1))

        feed.value = StockSnapshotView(StockSnapshotState.SAVED)
        assertThat(vm.uiState.value.snapshot?.state).isEqualTo(StockSnapshotState.SAVED)
    }

    @Test
    fun `a failed or unbound snapshot source hides the row and keeps the screen`() = runTest {
        val failing = model(snapshots = StockSnapshotFeed { flow { throw IllegalStateException("bridge gone") } })
        assertThat(failing.uiState.value.snapshot).isNull()
        assertThat(failing.uiState.value.loading).isFalse()
        assertThat(model().uiState.value.snapshot).isNull()
    }

    @Test
    fun `a failed journal read marks its parts unreadable instead of showing an empty list`() = runTest {
        val broken = object : JournalReadModel {
            override fun appliedNow(): Flow<List<AppliedRow>> = flow { throw IllegalStateException("db closed") }
            override fun allowedNow(): Flow<AllowedNow> = flow { throw IllegalStateException("db closed") }
            override fun changeLog(limit: Int): Flow<ChangeLog> = flow { throw IllegalStateException("db closed") }
            override fun changesIn(span: TimeSpan): Flow<List<ChangeEntry>> = flowOf(emptyList())
            override fun lastChangesOf(featureId: String, limit: Int): Flow<List<ChangeEntry>> = flowOf(emptyList())
        }
        val state = model(journal = broken).uiState.value
        assertThat(state.unreadable).containsExactly(ProtectReadPart.APPLIED, ProtectReadPart.ALLOWED, ProtectReadPart.LOG)
        assertThat(state.applied).isEmpty()
        assertThat(state.loading).isFalse()
    }

    @Test
    fun `a readable journal leaves nothing unreadable`() = runTest {
        val state = model(journal = StubJournal()).uiState.value
        assertThat(state.unreadable).isEmpty()
    }
}
