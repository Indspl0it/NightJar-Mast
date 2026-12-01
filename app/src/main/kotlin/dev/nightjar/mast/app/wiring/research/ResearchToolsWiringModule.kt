package dev.nightjar.mast.app.wiring.research

import android.content.Context
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.android.qualifiers.ApplicationContext
import dagger.hilt.components.SingletonComponent
import dev.nightjar.mast.app.wiring.bridge.BridgeMaskSelection
import dev.nightjar.mast.app.wiring.bridge.AppliedMaskSets
import dev.nightjar.mast.app.wiring.oem.MatchedDeviceProfile
import dev.nightjar.mast.app.wiring.resume.ResumeSignal
import dev.nightjar.mast.backend.bridgeclient.command.BridgeCommands
import dev.nightjar.mast.backend.bridgeclient.ipc.BridgeClient
import dev.nightjar.mast.backend.bridgeclient.ipc.BridgeState
import dev.nightjar.mast.core.api.event.EventBus
import dev.nightjar.mast.core.api.event.EventFilter
import dev.nightjar.mast.core.api.event.EventType
import dev.nightjar.mast.core.api.service.detection.CapabilityRegistry
import dev.nightjar.mast.core.api.store.JournalStore
import dev.nightjar.mast.dal.api.capability.AvailabilityStatus
import dev.nightjar.mast.enforcement.runtime.AndroidEnforcementLog
import dev.nightjar.mast.enforcement.runtime.EnforcementLog
import dev.nightjar.mast.enforcement.runtime.TxnIdSource
import dev.nightjar.mast.oem.oplus.ril.OplusRilPrimitives
import dev.nightjar.mast.replay.pipeline.detection.BaselineMetricNames
import dev.nightjar.mast.replay.pipeline.detection.ContextFieldTable
import dev.nightjar.mast.replay.pipeline.detection.ContractEventFields
import dev.nightjar.mast.research.celllock.CellBandLockPort
import dev.nightjar.mast.research.home.ModemRateSource
import dev.nightjar.mast.research.masks.data.MaskTemplateFiles
import dev.nightjar.mast.research.masks.data.MaskTrial
import dev.nightjar.mast.research.masks.data.ObservedRates
import dev.nightjar.mast.research.home.ResearchModeStore
import dev.nightjar.mast.research.nv.ResearchAuditLog
import dev.nightjar.mast.research.plugins.DeviceCapabilities
import dev.nightjar.mast.research.plugins.PluginCompiler
import dev.nightjar.mast.research.plugins.ResearchAudit
import dev.nightjar.mast.research.qmi.QmiWriteClient
import dev.nightjar.mast.research.testrule.corpus.CorpusStore
import dev.nightjar.mast.research.write.ResearchWriteAudit
import dev.nightjar.mast.research.write.ResearchWriteOutcome
import dev.nightjar.mast.research.write.ResearchWriteRequest
import dev.nightjar.mast.research.write.ResearchWriteSubmitter
import dev.nightjar.mast.store.api.CorpusDao
import dev.nightjar.mast.store.api.EventDao
import dev.nightjar.mast.store.api.ModemHealthDao
import dev.nightjar.mast.store.api.ResearchAuditDao
import dev.nightjar.mast.store.radio.TableChanges
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import java.io.File
import javax.inject.Singleton
import dev.nightjar.mast.research.masks.data.ProfileMaskSets as ResearchProfileMaskSets

/**
 * Binds the Research home rate chart and the log mask editor sources.
 *
 * - Home rate chart: the encrypted modem log records on the bus (live) and in the event store
 *   (24 hours), with the monitoring gaps of the modem health store.
 * - Mask editor: the mask sets of the matched device profile, the OEM DIAG templates on the
 *   read-only partitions, the stored per-code rates, and the mask trial over the bridge mask
 *   commands.
 * - Research audit: one `research_audit` table writer for the plug-in screen, the NV explorer and
 *   the research write step.
 * - Plug-ins: the analyzer compiler with the live guard schema, and the capabilities that are
 *   available or degraded now.
 * - Corpus: the corpus tables with the capture files in the app files folder.
 * - Cell and band lock: the OPLUS RIL primitives and the enforcement journal ([OplusCellBandLockPort]).
 *   A lock is a research write: no restore, not listed in Restore everything.
 *
 * - Research write: the enforcement journal and the bridge guarded writer
 *   ([GuardedResearchWriteSubmitter]). The QMI console sends a message that changes the modem
 *   through it as a research write ([SubmitterQmiWriteClient]).
 *
 * Not bound, with the reason:
 * - The corpus replay runner: no code in the app or the bridge decodes a stored QMDL or PCAP
 *   capture yet (the bridge answers the offline decode request as unsupported). Without it the
 *   corpus screen imports traces and says that runs are not available.
 * - The local analyzer registry: the live detection runtime loads its analyzers once at start
 *   and has no separate runtime for local plug-ins. Plug-ins are checked and stored, and do
 *   not run.
 */
@Module
@InstallIn(SingletonComponent::class)
object ResearchToolsWiringModule {

    /** The field number of `encrypted_log_meta` in the normalized event, which the event store keeps as the row type. */
    private const val ENCRYPTED_LOG_META_FIELD: Int = 27

    @Provides
    @Singleton
    fun modemRateSource(
        bus: EventBus,
        client: BridgeClient,
        events: EventDao,
        health: ModemHealthDao,
        changes: TableChanges,
        resume: ResumeSignal,
        @ApplicationContext context: Context,
    ): ModemRateSource =
        EncryptedLogRateSource(
            events = bus.events(EventFilter(types = setOf(EventType.ENCRYPTED_LOG_META))),
            monitored = { client.health.value.state == BridgeState.UP },
            history = StoreRateHistory(
                metaPayloads = { fromMs, toMs, limit ->
                    events.eventsBetween(fromMs, toMs, types = setOf(ENCRYPTED_LOG_META_FIELD), limit = limit)
                        .map { it.payload.toByteArray() }
                },
                firstStoredMs = { fromMs, toMs -> events.eventsBetween(fromMs, toMs, limit = 1).firstOrNull()?.tsMs },
                gaps = { fromMs, toMs -> health.gaps(fromMs, toMs).map { it.startMs..(it.endMs ?: toMs) } },
            ),
            wallMs = System::currentTimeMillis,
            io = Dispatchers.IO,
            changes = changes,
            refreshOn = resume.generation.map { },
            minuteTicks = MinuteTicks.of(context),
        )

    @Provides
    @Singleton
    fun profileMaskSets(matched: MatchedDeviceProfile): ResearchProfileMaskSets =
        DeviceProfileMaskSets(Dispatchers.IO) { matched.profile?.maskSets }

    @Provides
    @Singleton
    fun maskTemplateFiles(): MaskTemplateFiles = PartitionMaskTemplates(PartitionMaskTemplates.DEFAULT_ROOTS, Dispatchers.IO)

    @Provides
    @Singleton
    fun observedRates(health: ModemHealthDao): ObservedRates =
        StoredLogCodeRates({ fromMs, toMs -> health.rates(fromMs, toMs) }, System::currentTimeMillis)

    @Provides
    @Singleton
    fun maskTrial(commands: BridgeCommands, applied: AppliedMaskSets): MaskTrial = BridgeMaskTrial(
        sendApply = { set -> commands.applyMask(set) },
        restore = { commands.restoreMask() },
        // Only a trial changes the applied set, so the set before any trial is always the default set.
        sessionSet = { BridgeMaskSelection.DEFAULT.maskSet },
        scope = CoroutineScope(SupervisorJob() + Dispatchers.IO),
        onApplied = applied::apply,
        onPutBack = applied::clear,
    )

    @Provides
    @Singleton
    fun storeResearchAudit(dao: ResearchAuditDao): StoreResearchAudit = StoreResearchAudit(dao, System::currentTimeMillis)

    @Provides
    fun pluginAudit(audit: StoreResearchAudit): ResearchAudit = audit

    @Provides
    fun nvAudit(audit: StoreResearchAudit): ResearchAuditLog = audit

    @Provides
    fun writeAudit(audit: StoreResearchAudit): ResearchWriteAudit = audit

    @Provides
    @Singleton
    fun pluginCompiler(@ApplicationContext context: Context): PluginCompiler = RuntimePluginCompiler(
        schema = {
            val fields = ContractEventFields()
            val metrics = BaselineMetricNames.read { context.assets.open(BaselineMetricNames.ASSET_PATH) }
            fields.schema(metrics, ContextFieldTable(fields).types)
        },
        io = Dispatchers.IO,
    )

    @Provides
    @Singleton
    fun deviceCapabilities(registry: CapabilityRegistry): DeviceCapabilities = DeviceCapabilities {
        registry.availability.map { all ->
            all.filterValues { it.status == AvailabilityStatus.AVAILABLE || it.status == AvailabilityStatus.DEGRADED }.keys
        }
    }

    @Provides
    @Singleton
    fun researchWriteSubmitter(
        journal: JournalStore,
        commands: BridgeCommands,
        log: AndroidEnforcementLog,
        researchMode: ResearchModeStore,
    ): ResearchWriteSubmitter = seededResearchWrites(
        inner = GuardedResearchWriteSubmitter(
            journal = journal,
            send = { request -> commands.write(request, WRITE_TIMEOUT_MS) },
            nextTxn = TxnIdSource.PROCESS::next,
            wallMs = System::currentTimeMillis,
            researchOn = { runCatching { researchMode.enabled.first() }.getOrDefault(false) },
        ),
        journal = journal,
        log = log,
    )

    /** The QMI console write path: a QMI message is one research write over [ResearchWriteSubmitter]. */
    @Provides
    @Singleton
    fun qmiWriteClient(submitter: ResearchWriteSubmitter): QmiWriteClient = SubmitterQmiWriteClient(submitter)

    /**
     * [inner] with the process transaction IDs seeded from [journal] before each write, as the
     * runtime and the reverter do. After a restart with the clock set back, a research write then
     * gets an ID above every ID in the journal, so the journal does not refuse it as a repeat. The
     * seed reads the journal once per process; later writes do not read it again.
     */
    internal fun seededResearchWrites(
        inner: ResearchWriteSubmitter,
        journal: JournalStore,
        log: EnforcementLog,
        ids: TxnIdSource = TxnIdSource.PROCESS,
    ): ResearchWriteSubmitter = object : ResearchWriteSubmitter by inner {
        override suspend fun submit(request: ResearchWriteRequest): ResearchWriteOutcome {
            ids.seedFrom(journal, log)
            return inner.submit(request)
        }
    }

    /** The time limit of one research write, read-back included. */
    private const val WRITE_TIMEOUT_MS: Long = 30_000L

    @Provides
    @Singleton
    fun cellBandLockPort(
        primitives: OplusRilPrimitives,
        capabilities: CapabilityRegistry,
        journal: JournalStore,
        log: AndroidEnforcementLog,
    ): CellBandLockPort = OplusCellBandLockPort(primitives, capabilities, journal, log)

    @Provides
    @Singleton
    fun corpusStore(@ApplicationContext context: Context, dao: CorpusDao): CorpusStore =
        FileCorpusStore(dao, { File(context.filesDir, FileCorpusStore.DIR_NAME) }, Dispatchers.IO)
}
