package dev.nightjar.mast.ui.protect.rules.modem

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.BindsOptionalOf
import dagger.Module
import dagger.hilt.InstallIn
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.components.SingletonComponent
import dev.nightjar.mast.core.api.feature.FeatureDescriptor
import dev.nightjar.mast.core.api.feature.FeatureDescriptorSource
import dev.nightjar.mast.core.api.model.entity.JournalRecord
import dev.nightjar.mast.core.api.read.JournalReader
import dev.nightjar.mast.core.api.read.ProtectionState
import dev.nightjar.mast.core.api.read.ProtectionStateReader
import dev.nightjar.mast.core.api.service.control.PolicyEngineApi
import dev.nightjar.mast.core.api.store.BackupManifestStore
import dev.nightjar.mast.dal.api.plugin.SimSlot
import dev.nightjar.mast.dal.api.provider.extra.HookState
import dev.nightjar.mast.ui.protect.home.vm.ShieldAvailability
import dev.nightjar.mast.ui.protect.state.hold.ShieldHold
import dev.nightjar.mast.ui.protect.state.hold.ShieldHoldReader
import dev.nightjar.mast.ui.protect.state.lsposed.HookStatusReader
import dev.nightjar.mast.ui.protect.state.lsposed.lsposedAvailability
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onStart
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.transformLatest
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import java.util.Optional
import javax.inject.Inject

/**
 * The modem rules model. It reads the descriptors, the protection state, the backup list and the
 * enforcement journal when a module binds them.
 *
 * - A switch change stores a user override through the policy engine: "on" when the setting is
 *   off, "off" when it is on, for the whole phone. The reconciler and the enforcement runtime make
 *   the change; the screen never writes to the modem itself. With no backup, a change opens the
 *   backup flow first. Without a policy engine the screen says that the change is not available.
 * - Each row shows why the newest change of its setting did not apply, from the journal.
 *
 * "Back up now" starts the [ModemBackupRunner] when the app binds it. The bridge only reads the
 * partitions. When a run is done, the backup list is read again.
 */
@HiltViewModel
class ModemRulesViewModel internal constructor(
    reader: ProtectionStateReader?,
    descriptorSource: FeatureDescriptorSource?,
    backups: BackupManifestStore?,
    private val runner: ModemBackupRunner? = null,
    private val exporter: ModemBackupExporter? = null,
    private val engine: PolicyEngineApi? = null,
    journal: JournalReader? = null,
    values: ModemRuleValues? = null,
    private val backupSync: ModemBackupSync? = null,
    hookStatus: HookStatusReader? = null,
    holdReader: ShieldHoldReader? = null,
) : ViewModel() {

    @Inject
    internal constructor(
        reader: Optional<ProtectionStateReader>,
        descriptorSource: Optional<FeatureDescriptorSource>,
        backups: Optional<BackupManifestStore>,
        runner: Optional<ModemBackupRunner>,
        exporter: Optional<ModemBackupExporter>,
        engine: Optional<PolicyEngineApi>,
        journal: Optional<JournalReader>,
        values: Optional<ModemRuleValues>,
        backupSync: Optional<ModemBackupSync>,
        hookStatus: HookStatusReader,
        holdReader: ShieldHoldReader,
    ) : this(
        reader.orElse(null),
        descriptorSource.orElse(null),
        backups.orElse(null),
        runner.orElse(null),
        exporter.orElse(null),
        engine.orElse(null),
        journal.orElse(null),
        values.orElse(null),
        backupSync.orElse(null),
        hookStatus,
        holdReader,
    )

    private val local = MutableStateFlow(LocalState())

    private val runs: Flow<ModemBackupRun?> = runner?.state ?: flowOf(null)

    private val states: Flow<ProtectionState?> = reader?.let { source ->
        source.state()
            .map<ProtectionState, ProtectionState?> { it }
            .onStart { emit(null) }
            .catch { error ->
                if (error is CancellationException) throw error
                emit(null)
            }
    } ?: flowOf(null)

    /** Which shields are available. It changes when the root bridge connects after the screen opened. */
    private val shieldAvailability: Flow<Set<Pair<String, Boolean>>> =
        states.map { state -> state?.shields.orEmpty().map { it.featureId to it.available }.toSet() }
            .distinctUntilChanged()

    /**
     * Changes when the user asks for a new read, a backup run finishes, or the bridge connects
     * (the shields become available). These are the events that can change what a read finds.
     */
    private val backupReadTriggers: Flow<Triple<Int, Long?, Set<Pair<String, Boolean>>>> =
        combine(
            local.map { it.backupReads },
            runs.map { (it as? ModemBackupRun.Done)?.atMs },
            shieldAvailability,
        ) { reads, done, shields -> Triple(reads, done, shields) }.distinctUntilChanged()

    private val descriptors: Flow<List<FeatureDescriptor>?> = flow<List<FeatureDescriptor>?> {
        emit(null)
        val list = try {
            descriptorSource?.descriptors().orEmpty()
        } catch (error: CancellationException) {
            throw error
        } catch (_: Exception) {
            emptyList()
        }
        emit(list)
    }

    /**
     * The backup state. An empty list is shown as "no backup" only when the bridge answered. While it
     * does not answer (it connects after the screen opened) the state is "not known", and the read is
     * made again when the bridge connects (the shields become available), so the line never says "no
     * backup" for a backup that exists. There is no timer.
     */
    @OptIn(ExperimentalCoroutinesApi::class)
    private val backupStates: Flow<ModemBackup> = backups?.let { store ->
        backupReadTriggers.transformLatest {
            val confirmed = syncBackups()
            val backup = try {
                modemBackup(store.list())
            } catch (error: CancellationException) {
                throw error
            } catch (_: Exception) {
                ModemBackup.Unknown
            }
            val unconfirmedEmpty = backup == ModemBackup.None && !confirmed
            emit(if (unconfirmedEmpty) ModemBackup.Unknown else backup)
        }.onStart { emit(ModemBackup.Unknown) }
    } ?: flowOf(ModemBackup.NotAvailable)

    /** Why the newest change of each feature did not apply. Empty without a journal or when it fails. */
    private val problems: Flow<Map<String, ModemRuleProblem>> = journal?.let { source ->
        source.recent(JOURNAL_LIMIT)
            .map<List<JournalRecord>, Map<String, ModemRuleProblem>> { ruleProblems(it) }
            .catch { error ->
                if (error is CancellationException) throw error
                emit(emptyMap())
            }
            .onStart { emit(emptyMap()) }
    } ?: flowOf(emptyMap())

    /** Changes when the journal gets a new record or a record changes state. */
    private val journalChanges: Flow<Int> = journal?.let { source ->
        source.recent(JOURNAL_LIMIT)
            .map { list -> list.fold(list.size) { acc, r -> acc * HASH_PRIME + r.txnId.hashCode() + r.state.ordinal } }
            .distinctUntilChanged()
            .catch { error ->
                if (error is CancellationException) throw error
                emit(0)
            }
            .onStart { emit(0) }
    } ?: flowOf(0)

    /**
     * The value of each row on the phone now. Read again when the descriptors load, when the journal
     * changes, when a shield becomes available or unavailable (for example when the root bridge
     * connects after the screen opened), when a backup run ends and after each saved change. A row
     * that could not be read is read again at the next of these events, so a source that comes up
     * late still shows its value. There is no timer. Empty without a reader.
     */
    @OptIn(ExperimentalCoroutinesApi::class)
    private val currentValues: Flow<Map<String, ModemRuleValue>> = values?.let { reader ->
        combine(
            descriptors.filterNotNull(),
            journalChanges,
            local.map { it.valueReads }.distinctUntilChanged(),
            shieldAvailability,
            runs.map { (it as? ModemBackupRun.Done)?.atMs }.distinctUntilChanged(),
        ) { list, _, _, _, _ ->
            list
        }.transformLatest { list ->
            emit(readValues(reader, list))
        }
            .catch { error ->
                if (error is CancellationException) throw error
                emit(emptyMap())
            }
            .onStart { emit(emptyMap()) }
    } ?: flowOf(emptyMap())

    /** The LSPosed plug-in state. A row that needs it shows "Needs LSPosed" while it is not active. */
    private val hooks: Flow<HookState?> = hookStatus?.state ?: flowOf(null)

    /**
     * The changes that wait for a cause to clear. A refused change leaves no journal record, so the
     * row shows the hold as its problem. The flow emits at each change: nothing polls.
     */
    private val holds: Flow<Map<String, ShieldHold>> = holdReader?.holds ?: flowOf(emptyMap())

    private val extras: Flow<Extras> =
        combine(local, problems, currentValues, hooks, holds.onStart { emit(emptyMap()) }) { l, p, v, h, held ->
            Extras(l, p, v, h, held)
        }

    /** The single screen state. */
    val uiState: StateFlow<ModemRulesUiState> =
        combine(states, descriptors, backupStates, extras, runs) { state, list, backup, extra, run ->
            val local = extra.local
            ModemRulesUiState(
                loading = list == null,
                hardening = lsposed(hardeningItems(list.orEmpty(), state).map { it.withExtras(extra) }, list, extra),
                moreShields = lsposed(moreShieldItems(list.orEmpty(), state).map { it.withExtras(extra) }, list, extra),
                backup = backup,
                backupFlowOpen = local.backupFlowOpen,
                notice = local.notice,
                backupRun = run,
                export = local.export,
            )
        }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(STOP_TIMEOUT_MS), ModemRulesUiState())

    /**
     * The user moved the switch of a modem hardening row. The opposite value goes to the policy at
     * once. A backup stays optional.
     */
    fun onToggleHardening(featureId: String) {
        val state = uiState.value
        val item = state.hardening.firstOrNull { it.featureId == featureId } ?: return
        if (item.availability == ShieldAvailability.NOT_ON_THIS_PHONE) return
        if (item.availability == ShieldAvailability.NEEDS_LSPOSED) return
        if (item.availability == ShieldAvailability.HOOK_NOT_LINKED) return
        save(item)
    }

    /**
     * Stores the opposite value of [item] as a device-wide override. A second change of the same
     * row while the first is saved does nothing.
     */
    private fun save(item: ModemRuleItem) {
        val policy = engine
        if (policy == null) {
            local.update { it.copy(notice = ModemNotice.CHANGE_NOT_AVAILABLE) }
            return
        }
        if (item.featureId in local.value.saving) return
        val next = !item.on
        local.update { it.copy(saving = it.saving + (item.featureId to next), notice = null) }
        viewModelScope.launch {
            val notice = try {
                policy.setOverride(SimSlot.DEVICE, item.featureId, if (next) VALUE_ON else VALUE_OFF)
                null
            } catch (error: CancellationException) {
                throw error
            } catch (_: Exception) {
                ModemNotice.CHANGE_NOT_SAVED
            }
            local.update { it.copy(saving = it.saving - item.featureId, notice = notice, valueReads = it.valueReads + 1) }
        }
    }

    /** The user opened the backup flow from the header. */
    fun onOpenBackup() {
        local.update { it.copy(backupFlowOpen = true) }
    }

    /**
     * The user asked to back up the modem. With no backup runner bound, nothing runs and the sheet
     * says so. A second tap while a run is active does nothing.
     */
    fun onStartBackup() {
        val run = runner
        if (run == null) {
            local.update { it.copy(notice = ModemNotice.BACKUP_NOT_AVAILABLE) }
            return
        }
        local.update { it.copy(notice = null) }
        run.start()
    }

    /**
     * The user asked to copy the backups off this phone. The bridge copies the newest complete
     * backup to the Download folder, and the sheet shows where. A second tap while a copy runs does
     * nothing. With no exporter bound, the sheet says that copying is not available.
     */
    fun onCopyBackups() {
        val export = exporter
        if (export == null) {
            local.update { it.copy(notice = ModemNotice.EXPORT_NOT_AVAILABLE) }
            return
        }
        if (local.value.export == ModemBackupExport.Running) return
        local.update { it.copy(notice = null, export = ModemBackupExport.Running) }
        viewModelScope.launch {
            val result = try {
                export.export()
            } catch (error: CancellationException) {
                throw error
            } catch (_: Exception) {
                ModemBackupExport.Failed(ModemExportFailure.COPY_FAILED)
            }
            local.update { it.copy(export = result) }
        }
    }

    /** The user closed the backup flow. The backup list is read again. */
    fun onCloseBackup() {
        local.update {
            it.copy(backupFlowOpen = false, notice = null, backupReads = it.backupReads + 1)
        }
    }

    /** The screen showed the notice. */
    fun onNoticeShown() {
        local.update { it.copy(notice = null) }
    }

    /**
     * The state that only this screen knows.
     *
     * @property saving The switch value of each feature whose change goes to the policy now.
     */
    private data class LocalState(
        val backupFlowOpen: Boolean = false,
        val notice: ModemNotice? = null,
        val backupReads: Int = 0,
        val export: ModemBackupExport? = null,
        val saving: Map<String, Boolean> = emptyMap(),
        val valueReads: Int = 0,
    )

    /** The screen state next to the sources: local state, journal problems and current values. */
    private data class Extras(
        val local: LocalState,
        val problems: Map<String, ModemRuleProblem>,
        val values: Map<String, ModemRuleValue>,
        val hook: HookState?,
        val holds: Map<String, ShieldHold>,
    )

    /** Gives the rows that need the LSPosed plug-in the availability of the plug-in state. */
    private fun lsposed(items: List<ModemRuleItem>, list: List<FeatureDescriptor>?, extra: Extras): List<ModemRuleItem> {
        val levels = list.orEmpty().associate { it.id to it.minInstallLevel }
        return items.map {
            val level = levels[it.featureId] ?: return@map it
            val availability = lsposedAvailability(level, extra.hook, it.availability)
            if (availability == it.availability) it else it.copy(availability = availability, on = false)
        }
    }

    /** This row with the value being saved, the problem of the newest change and the current value. */
    private fun ModemRuleItem.withExtras(extra: Extras): ModemRuleItem {
        val savingValue = extra.local.saving[featureId]
        val actual = extra.values[featureId] ?: ModemRuleValue.UNKNOWN
        // The switch follows the value on the phone when it is known, so the switch and the row text
        // never disagree. Else it shows the policy value.
        val shown = when (actual) {
            ModemRuleValue.ON, ModemRuleValue.PARTIAL -> true
            ModemRuleValue.OFF -> false
            else -> on
        }
        return copy(
            on = savingValue ?: shown,
            saving = savingValue != null,
            problem = extra.holds[featureId]?.let(::problemOf) ?: extra.problems[featureId],
            current = actual,
        )
    }

    /**
     * Copies the backup of the writer into the list first. A failed copy changes nothing. Returns
     * false when the bridge did not answer, so the list may be incomplete.
     */
    private suspend fun syncBackups(): Boolean {
        val sync = backupSync ?: return true
        return try {
            sync.sync()
        } catch (error: CancellationException) {
            throw error
        } catch (_: Exception) {
            // The list still shows what it has.
            false
        }
    }

    /** Reads the current value of every modem rule row at the same time. A failed read is unknown. */
    private suspend fun readValues(
        reader: ModemRuleValues,
        list: List<FeatureDescriptor>,
    ): Map<String, ModemRuleValue> {
        val rows = (hardeningItems(list, null) + moreShieldItems(list, null)).map { it.featureId }.toSet()
        val perSim = list.associate { it.id to it.perSim }
        return coroutineScope {
            rows.map { id ->
                async {
                    val value = try {
                        reader.current(id, perSim[id] == true)
                    } catch (error: CancellationException) {
                        throw error
                    } catch (_: Exception) {
                        ModemRuleValue.UNKNOWN
                    }
                    id to value
                }
            }.awaitAll().toMap()
        }
    }

    private companion object {
        const val STOP_TIMEOUT_MS = 5_000L
        const val JOURNAL_LIMIT = 200
        const val HASH_PRIME = 31
        const val VALUE_ON = "on"
        const val VALUE_OFF = "off"
    }
}

/** Declares the optional sources of the modem rules. */
@Module
@InstallIn(SingletonComponent::class)
internal abstract class ModemRulesSourcesModule {
    @BindsOptionalOf
    abstract fun backupManifestStore(): BackupManifestStore

    @BindsOptionalOf
    abstract fun modemBackupRunner(): ModemBackupRunner

    @BindsOptionalOf
    abstract fun modemBackupExporter(): ModemBackupExporter

    @BindsOptionalOf
    abstract fun modemRuleValues(): ModemRuleValues

    @BindsOptionalOf
    abstract fun modemBackupSync(): ModemBackupSync
}
