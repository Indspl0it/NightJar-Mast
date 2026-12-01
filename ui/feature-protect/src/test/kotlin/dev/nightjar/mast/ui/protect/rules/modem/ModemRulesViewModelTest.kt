package dev.nightjar.mast.ui.protect.rules.modem

import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.core.api.feature.FeatureDescriptor
import dev.nightjar.mast.core.api.feature.FeatureDescriptorSource
import dev.nightjar.mast.core.api.feature.FeatureDescriptorYaml
import dev.nightjar.mast.core.api.model.detection.IncidentId
import dev.nightjar.mast.core.api.model.entity.BackupManifest
import dev.nightjar.mast.core.api.model.entity.JournalRecord
import dev.nightjar.mast.core.api.model.policy.JournalState
import dev.nightjar.mast.core.api.model.policy.Level
import dev.nightjar.mast.core.api.model.policy.PolicyState
import dev.nightjar.mast.core.api.read.JournalReader
import dev.nightjar.mast.core.api.read.ProtectionState
import dev.nightjar.mast.core.api.read.ProtectionStateReader
import dev.nightjar.mast.core.api.read.ShieldState
import dev.nightjar.mast.core.api.store.BackupManifestStore
import dev.nightjar.mast.dal.api.plugin.SimSlot
import dev.nightjar.mast.dal.api.plugin.TxnId
import dev.nightjar.mast.ui.protect.RecordingPolicyEngine
import dev.nightjar.mast.ui.protect.home.vm.ShieldAvailability
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Before
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class ModemRulesViewModelTest {
    @Before
    fun setUp() {
        Dispatchers.setMain(UnconfinedTestDispatcher())
    }

    @After
    fun tearDown() {
        Dispatchers.resetMain()
    }

    private fun descriptor(
        id: String,
        group: String,
        order: Int,
        restart: Boolean,
        requiresAll: String = "ctl.nv.write",
    ) = FeatureDescriptorYaml.decode(
        """
        id: $id
        kind: enforcement
        category: net_type_cipher_policy
        title: "@string/test_title"
        summary: "@string/test_summary"
        requires:
          all: [$requiresAll]
          any: [sys.root]
        min_install_level: L1
        tiers: [T1]
        status: proven
        per_sim: false
        cost:
          text: "@string/test_cost"
          impact: coverage_loss
        revert:
          type: automatic
          text: "@string/test_revert"
        restart_required: $restart
        presets:
          watch: suggest
          guard: on_where_available
          lockdown: "on"
        shield:
          visible: true
          group: $group
          order: $order
        action_ids: [$id]
        safety_radio_write: true
        """.trimIndent(),
    )

    private val descriptors = listOf(
        descriptor("nv_b", "modem_hardening", order = 20, restart = true),
        descriptor("nv_a", "modem_hardening", order = 10, restart = false),
        descriptor("block_2g", "common", order = 10, restart = false),
        descriptor("extra_shield", "common", order = 50, restart = false),
    )

    private class Source(private val list: List<FeatureDescriptor>) : FeatureDescriptorSource {
        override suspend fun descriptors(): List<FeatureDescriptor> = list
    }

    private fun protectionState(nvBAvailable: Boolean = false) = ProtectionState(
        policies = listOf(PolicyState(SimSlot.DEVICE, Level.GUARD, updatedMs = 1)),
        shields = listOf(
            ShieldState("nv_a", enabled = false, available = true),
            ShieldState("nv_b", enabled = true, available = nvBAvailable),
        ),
        updatedMs = 1,
    )

    private fun reader() = object : ProtectionStateReader {
        override fun state(): Flow<ProtectionState> = flowOf(protectionState())
    }

    /** A reader whose state the test changes, as when the root bridge connects after the screen opened. */
    private inner class LiveReader : ProtectionStateReader {
        private val current = MutableStateFlow(protectionState())

        override fun state(): Flow<ProtectionState> = current

        fun bridgeConnects() {
            current.value = protectionState(nvBAvailable = true)
        }
    }

    private class Backups(private val items: List<BackupManifest>) : BackupManifestStore {
        override suspend fun add(manifest: BackupManifest): Long = error("The screen never writes a backup.")

        override suspend fun list(): List<BackupManifest> = items

        override suspend fun latest(partition: String): BackupManifest? = items.lastOrNull { it.partition == partition }

        override suspend fun markVerified(id: Long, atMs: Long) = error("The screen never writes a backup.")

        override suspend fun markExported(id: Long, atMs: Long) = error("The screen never writes a backup.")
    }

    private fun manifest(partition: String, ts: Long, exported: Long?) = BackupManifest(
        partition = partition,
        sha256 = "a".repeat(64),
        sizeBytes = 2_097_152,
        tsMs = ts,
        location = "backups/synthetic",
        exportedMs = exported,
    )

    /** A backup list that the fake runner fills, as the bridge runner does after a run. */
    private class GrowingBackups : BackupManifestStore {
        val items = mutableListOf<BackupManifest>()

        override suspend fun add(manifest: BackupManifest): Long {
            items += manifest
            return items.size.toLong()
        }

        override suspend fun list(): List<BackupManifest> = items.reversed()

        override suspend fun latest(partition: String): BackupManifest? = items.lastOrNull { it.partition == partition }

        override suspend fun markVerified(id: Long, atMs: Long) = Unit

        override suspend fun markExported(id: Long, atMs: Long) = Unit
    }

    private class Runner(private val onStart: Runner.() -> Unit = {}) : ModemBackupRunner {
        override val state = MutableStateFlow<ModemBackupRun?>(null)
        var starts = 0

        override fun start() {
            starts += 1
            onStart()
        }
    }

    private class Journal(records: List<JournalRecord>) : JournalReader {
        val records = MutableStateFlow(records)

        override fun recent(limit: Int): Flow<List<JournalRecord>> = records

        override fun transaction(id: TxnId): Flow<JournalRecord?> = flowOf(null)

        override fun forIncident(id: IncidentId): Flow<List<JournalRecord>> = flowOf(emptyList())

        override fun revertible(): Flow<List<JournalRecord>> = flowOf(emptyList())
    }

    private fun record(featureId: String, txn: Long, state: JournalState, reason: String?, begun: Long) = JournalRecord(
        txnId = TxnId(txn),
        featureId = featureId,
        actionId = featureId,
        mechanism = "efs2",
        target = "/nv/item_files/test",
        prevValue = "00",
        newValue = "01",
        state = state,
        trigger = "user",
        abortReason = reason,
        begunMs = begun,
        committedMs = if (state == JournalState.COMMITTED) begun + 1 else null,
    )

    private val withBackup = listOf(manifest("fsg", 10, 11), manifest("modemst1", 20, null))

    @Suppress("LongParameterList")
    private fun TestScope.model(
        backups: BackupManifestStore? = Backups(emptyList()),
        runner: ModemBackupRunner? = null,
        exporter: ModemBackupExporter? = null,
        engine: RecordingPolicyEngine? = null,
        journal: JournalReader? = null,
        values: ModemRuleValues? = null,
    ) = ModemRulesViewModel(reader(), Source(descriptors), backups, runner, exporter, engine, journal, values).also { vm ->
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { vm.uiState.collect {} }
    }

    @Test
    fun `a row that needs the LSPosed plug-in says so while the plug-in is not active`() = runTest {
        val hookRow = descriptor("hook_row", "modem_hardening", order = 30, restart = false)
            .copy(minInstallLevel = dev.nightjar.mast.dal.api.capability.InstallLevel.L3)
        val vm = ModemRulesViewModel(
            reader(), Source(descriptors + hookRow), Backups(withBackup), null, null, null, null, null,
            null, dev.nightjar.mast.ui.protect.state.lsposed.HookStatusReader(null as dev.nightjar.mast.dal.api.provider.extra.HookPolicyChannel?),
        )
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { vm.uiState.collect {} }
        val state = vm.uiState.first { !it.loading && it.hardening.size == 3 }
        val row = state.hardening.first { it.featureId == "hook_row" }
        assertThat(row.availability).isEqualTo(ShieldAvailability.NEEDS_LSPOSED)
        assertThat(row.on).isFalse()
        // A row of install level 1 is not affected.
        assertThat(state.hardening.first { it.featureId == "nv_a" }.availability).isNotEqualTo(ShieldAvailability.NEEDS_LSPOSED)
    }

    @Test
    fun `rows that live on another screen are not listed`() {
        val all = descriptors + listOf(
            descriptor("crash_cell_quarantine", "modem_hardening", order = 30, restart = false),
            descriptor("radio_kill_switch", "modem_hardening", order = 40, restart = false),
            descriptor("block_3g", "common", order = 60, restart = false),
            descriptor("qcom_fake_bts_barring", "common", order = 70, restart = false),
            descriptor("volte_vowifi_kill", "common", order = 80, restart = false),
        )
        // The cell rows have no other list: this screen is their home.
        assertThat(hardeningItems(all, null).map { it.featureId })
            .containsExactly("nv_a", "nv_b", "crash_cell_quarantine").inOrder()
        assertThat(moreShieldItems(all, null).map { it.featureId }).containsExactly("extra_shield")
    }

    @Test
    fun `lists modem hardening in order and the extra common shields`() = runTest {
        val state = model().uiState.first { !it.loading && it.backup != ModemBackup.Unknown }
        assertThat(state.hardening.map { it.featureId }).containsExactly("nv_a", "nv_b").inOrder()
        assertThat(state.hardening[1].restartRequired).isTrue()
        assertThat(state.hardening[1].availability).isEqualTo(ShieldAvailability.NOT_ON_THIS_PHONE)
        assertThat(state.hardening[1].on).isFalse()
        // Block 2G is on the Protect tab, so it is not a "more" shield.
        assertThat(state.moreShields.map { it.featureId }).containsExactly("extra_shield")
        assertThat(state.backup).isEqualTo(ModemBackup.None)
    }

    @Test
    fun `a modem change applies with no backup and the backup flow stays closed`() = runTest {
        val engine = RecordingPolicyEngine()
        val vm = model(engine = engine)
        vm.uiState.first { !it.loading && it.backup == ModemBackup.None }
        vm.onToggleHardening("nv_a")
        assertThat(engine.overrides).hasSize(1)
        assertThat(vm.uiState.value.backupFlowOpen).isFalse()
        vm.onOpenBackup()
        vm.onStartBackup()
        assertThat(vm.uiState.value.notice).isEqualTo(ModemNotice.BACKUP_NOT_AVAILABLE)
        vm.onCloseBackup()
        assertThat(vm.uiState.value.backupFlowOpen).isFalse()
    }

    @Test
    fun `back up now starts the runner and a finished run reads the backup list again`() = runTest {
        val store = GrowingBackups()
        val runner = Runner {
            state.value = ModemBackupRun.Running(listOf("modemst1"))
            store.items += manifest("modemst1", 40, null)
            state.value = ModemBackupRun.Done(listOf(BackupPartition("modemst1", 2_097_152, "a".repeat(64), 40)), 40)
        }
        val vm = model(backups = store, runner = runner)
        vm.uiState.first { !it.loading && it.backup == ModemBackup.None }
        vm.onOpenBackup()
        vm.onStartBackup()
        assertThat(runner.starts).isEqualTo(1)
        val done = vm.uiState.first { it.backup is ModemBackup.Present }
        assertThat(done.backupRun).isInstanceOf(ModemBackupRun.Done::class.java)
        assertThat(done.notice).isNull()
        assertThat((done.backup as ModemBackup.Present).latestMs).isEqualTo(40)
    }

    @Test
    fun `a failed run keeps the backup state and shows the reason`() = runTest {
        val runner = Runner { state.value = ModemBackupRun.Failed(ModemBackupFailure.BRIDGE_DOWN) }
        val vm = model(runner = runner)
        vm.uiState.first { !it.loading && it.backup == ModemBackup.None }
        vm.onStartBackup()
        val state = vm.uiState.first { it.backupRun != null }
        assertThat(state.backupRun).isEqualTo(ModemBackupRun.Failed(ModemBackupFailure.BRIDGE_DOWN))
        assertThat(state.backup).isEqualTo(ModemBackup.None)
    }

    @Test
    fun `copy backups shows the destination or the reason`() = runTest {
        val noExporter = model()
        noExporter.onCopyBackups()
        assertThat(noExporter.uiState.value.notice).isEqualTo(ModemNotice.EXPORT_NOT_AVAILABLE)

        var calls = 0
        val done = model(
            exporter = object : ModemBackupExporter {
                override suspend fun export(): ModemBackupExport {
                    calls++
                    return ModemBackupExport.Done("/storage/emulated/0/Download/NightJar/modem-backup-1")
                }
            },
        )
        done.onCopyBackups()
        val copied = done.uiState.first { it.export is ModemBackupExport.Done }
        assertThat((copied.export as ModemBackupExport.Done).path).endsWith("modem-backup-1")
        assertThat(copied.notice).isNull()
        assertThat(calls).isEqualTo(1)

        val failed = model(
            exporter = object : ModemBackupExporter {
                override suspend fun export(): ModemBackupExport = throw IllegalStateException("x")
            },
        )
        failed.onCopyBackups()
        assertThat(failed.uiState.first { it.export is ModemBackupExport.Failed }.export)
            .isEqualTo(ModemBackupExport.Failed(ModemExportFailure.COPY_FAILED))
    }

    @Test
    fun `every export failure has its own message`() {
        val messages = ModemExportFailure.entries.map(::exportFailureText)
        assertThat(messages.toSet()).hasSize(ModemExportFailure.entries.size)
    }

    @Test
    fun `every backup failure has its own message`() {
        val messages = ModemBackupFailure.entries.map(::backupFailureText)
        assertThat(messages.toSet()).hasSize(ModemBackupFailure.entries.size)
    }

    @Test
    fun `with a backup and no policy engine a change says not available`() = runTest {
        val vm = model(backups = Backups(withBackup))
        val ready = vm.uiState.first { it.backup is ModemBackup.Present && !it.loading }
        val backup = ready.backup as ModemBackup.Present
        assertThat(backup.latestMs).isEqualTo(20)
        vm.onToggleHardening("nv_a")
        assertThat(vm.uiState.value.backupFlowOpen).isFalse()
        assertThat(vm.uiState.value.notice).isEqualTo(ModemNotice.CHANGE_NOT_AVAILABLE)
    }

    @Test
    fun `a change of network selection and a persistent write both apply at once`() = runTest {
        val cell = descriptor("avoid_suspect_cell", "modem_hardening", order = 5, restart = false, requiresAll = "ctl.cell.avoid")
        val engine = RecordingPolicyEngine()
        val vm = ModemRulesViewModel(
            reader(), Source(descriptors + cell), Backups(emptyList()), null, null, engine, null, null,
        )
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { vm.uiState.collect {} }
        vm.uiState.first { !it.loading && it.backup == ModemBackup.None }

        vm.onToggleHardening("avoid_suspect_cell")
        assertThat(engine.overrides).containsExactly(Triple(SimSlot.DEVICE, "avoid_suspect_cell", "on"))
        assertThat(vm.uiState.value.backupFlowOpen).isFalse()

        vm.onToggleHardening("nv_a")
        assertThat(vm.uiState.value.backupFlowOpen).isFalse()
        assertThat(engine.overrides).hasSize(2)
    }

    @Test
    fun `with a backup a change goes to the policy as a device override`() = runTest {
        val engine = RecordingPolicyEngine()
        val vm = model(backups = Backups(withBackup), engine = engine)
        vm.uiState.first { it.backup is ModemBackup.Present && !it.loading }
        vm.onToggleHardening("nv_a")
        assertThat(engine.overrides).containsExactly(Triple(SimSlot.DEVICE, "nv_a", "on"))
        assertThat(vm.uiState.value.notice).isNull()
        assertThat(vm.uiState.value.backupFlowOpen).isFalse()
        assertThat(vm.uiState.value.hardening.first { it.featureId == "nv_a" }.saving).isFalse()
    }

    @Test
    fun `a refused change says it was not saved`() = runTest {
        val engine = RecordingPolicyEngine().apply { failure = IllegalStateException("refused") }
        val vm = model(backups = Backups(withBackup), engine = engine)
        vm.uiState.first { it.backup is ModemBackup.Present && !it.loading }
        vm.onToggleHardening("nv_a")
        val state = vm.uiState.first { it.notice != null }
        assertThat(state.notice).isEqualTo(ModemNotice.CHANGE_NOT_SAVED)
        assertThat(state.hardening.first { it.featureId == "nv_a" }.on).isFalse()
    }

    @Test
    fun `a row shows why its newest change did not apply`() = runTest {
        val journal = Journal(
            listOf(
                record("nv_a", 1, JournalState.COMMITTED, null, begun = 10),
                record("nv_a", 2, JournalState.ABORTED, "action_preflight: prev_mismatch: the value changed", begun = 20),
                record("nv_b", 3, JournalState.ABORTED, "action_preflight: prev_mismatch: x", begun = 30),
                record("nv_b", 4, JournalState.COMMITTED, null, begun = 40),
            ),
        )
        val vm = model(journal = journal)
        val state = vm.uiState.first { !it.loading && it.hardening.any { row -> row.problem != null } }
        assertThat(state.hardening.first { it.featureId == "nv_a" }.problem).isEqualTo(ModemRuleProblem.FAILED)
        // A newer change that applied clears the problem.
        assertThat(state.hardening.first { it.featureId == "nv_b" }.problem).isNull()
    }

    @Test
    fun `each row shows the value on the phone now`() = runTest {
        val reads = mutableListOf<String>()
        val values = ModemRuleValues { id, _ ->
            reads += id
            when (id) {
                "nv_a" -> ModemRuleValue.ON
                "nv_b" -> ModemRuleValue.OFF
                else -> error("cannot read")
            }
        }
        val vm = model(values = values)
        val state = vm.uiState.first { s -> s.hardening.any { it.current != ModemRuleValue.UNKNOWN } }
        assertThat(state.hardening.first { it.featureId == "nv_a" }.current).isEqualTo(ModemRuleValue.ON)
        assertThat(state.hardening.first { it.featureId == "nv_b" }.current).isEqualTo(ModemRuleValue.OFF)
        // A read that fails is unknown, and the other rows still show their value.
        assertThat(state.moreShields.single().current).isEqualTo(ModemRuleValue.UNKNOWN)
        // Only the rows of this screen are read: block 2G is on the Protect tab.
        assertThat(reads).containsNoneIn(listOf("block_2g"))
    }

    @Test
    fun `an empty backup list is not called no backup while the bridge did not answer`() = runTest {
        var answers = 0
        var bridgeUp = false
        val sync = ModemBackupSync {
            answers++
            bridgeUp
        }
        val live = LiveReader()
        val vm = ModemRulesViewModel(
            live, Source(descriptors), Backups(emptyList()), null, null, null, null, null, sync,
        )
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { vm.uiState.collect {} }
        // While the bridge is silent the line says the state is not known, never that there is no backup.
        vm.uiState.first { !it.loading }
        assertThat(vm.uiState.value.backup).isEqualTo(ModemBackup.Unknown)
        // No timer asks again: only an event does.
        advanceTimeBy(60 * 60 * 1_000L)
        val before = answers
        assertThat(vm.uiState.value.backup).isEqualTo(ModemBackup.Unknown)
        // The bridge connects: its shields become available, so the list is read again and now it counts.
        bridgeUp = true
        live.bridgeConnects()
        val final = vm.uiState.first { it.backup != ModemBackup.Unknown }
        assertThat(final.backup).isEqualTo(ModemBackup.None)
        assertThat(answers).isGreaterThan(before)
    }

    @Test
    fun `a row that could not be read is read again at the next event and not before`() = runTest {
        var ready = false
        var reads = 0
        // The source is not ready at the first read, as when the root bridge connects after the screen opened.
        val values = ModemRuleValues { id, _ ->
            if (id == "nv_a") reads++
            if (id == "nv_a" && !ready) ModemRuleValue.UNKNOWN else ModemRuleValue.ON
        }
        val live = LiveReader()
        val vm = ModemRulesViewModel(live, Source(descriptors), Backups(emptyList()), null, null, null, null, values)
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { vm.uiState.collect {} }
        vm.uiState.first { s -> s.hardening.any { it.featureId == "nv_a" } }
        assertThat(vm.uiState.value.hardening.first { it.featureId == "nv_a" }.current).isEqualTo(ModemRuleValue.UNKNOWN)
        // No timer reads again.
        val before = reads
        advanceTimeBy(60 * 60 * 1_000L)
        assertThat(reads).isEqualTo(before)
        // The bridge connects: the row is read again and shows its value.
        ready = true
        live.bridgeConnects()
        val state = vm.uiState.first { s -> s.hardening.any { it.featureId == "nv_a" && it.current == ModemRuleValue.ON } }
        assertThat(state.hardening.first { it.featureId == "nv_a" }.current).isEqualTo(ModemRuleValue.ON)
        assertThat(reads).isGreaterThan(before)
    }

    @Test
    fun `the switch follows the value on the phone when it is known`() = runTest {
        val values = ModemRuleValues { id, _ -> if (id == "nv_a") ModemRuleValue.ON else ModemRuleValue.OFF }
        val vm = model(values = values)
        val state = vm.uiState.first { s -> s.hardening.any { it.current != ModemRuleValue.UNKNOWN } }
        assertThat(state.hardening.first { it.featureId == "nv_a" }.on).isTrue()
        assertThat(state.hardening.first { it.featureId == "nv_b" }.on).isFalse()
    }

    @Test
    fun `every current value has its own text`() {
        val texts = ModemRuleValue.entries.map(::currentValueText)
        assertThat(texts.toSet()).hasSize(ModemRuleValue.entries.size)
    }

    @Test
    fun `journal reasons map to their problem`() {
        assertThat(ruleProblemOf("loop_guard: the phone changed the value back")).isEqualTo(ModemRuleProblem.CHANGED_BACK)
        assertThat(ruleProblemOf("action_preflight: hard_ban: imei")).isEqualTo(ModemRuleProblem.FAILED)
        assertThat(ruleProblemOf("readback_mismatch (undone): actual=00")).isEqualTo(ModemRuleProblem.READBACK_MISMATCH)
        assertThat(ruleProblemOf("action_preflight: unsupported")).isEqualTo(ModemRuleProblem.UNSUPPORTED)
        assertThat(ruleProblemOf("action_preflight: not_available: no device profile matched this phone"))
            .isEqualTo(ModemRuleProblem.NOT_AVAILABLE)
        assertThat(ruleProblemOf("apply_failed (the setting files cannot be read)")).isEqualTo(ModemRuleProblem.FAILED)
        assertThat(ruleProblemOf(null)).isEqualTo(ModemRuleProblem.FAILED)
    }

    @Test
    fun `every problem has its own message`() {
        val messages = ModemRuleProblem.entries.map(::ruleProblemText)
        assertThat(messages.toSet()).hasSize(ModemRuleProblem.entries.size)
    }

    @Test
    fun `a row this phone cannot use is ignored and a usable row changes at once`() = runTest {
        val vm = model(backups = Backups(withBackup), engine = RecordingPolicyEngine())
        vm.uiState.first { !it.loading && it.backup is ModemBackup.Present }
        vm.onToggleHardening("nv_b")
        assertThat(vm.uiState.value.notice).isNull()
        vm.onToggleHardening("nv_a")
        assertThat(vm.uiState.value.backupFlowOpen).isFalse()
    }

    @Test
    fun `newest backup per partition`() {
        val backup = modemBackup(listOf(manifest("fsg", 10, 11), manifest("fsg", 30, null))) as ModemBackup.Present
        assertThat(backup.partitions.single().atMs).isEqualTo(30)
        assertThat(modemBackup(emptyList())).isEqualTo(ModemBackup.None)
    }
}
