package dev.nightjar.mast.app.wiring.readmodels

import kotlinx.coroutines.flow.map
import android.content.Context
import android.media.MediaScannerConnection
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.android.qualifiers.ApplicationContext
import dagger.hilt.components.SingletonComponent
import dev.nightjar.mast.app.wiring.resume.ResumeSignal
import dev.nightjar.mast.app.wiring.startup.AppStartScope
import dev.nightjar.mast.backend.bridgeclient.command.BridgeBackupStatus
import dev.nightjar.mast.backend.bridgeclient.ipc.BridgeReplyReasons
import dev.nightjar.mast.backend.bridgeclient.command.BridgeCommands
import dev.nightjar.mast.core.api.event.EventBus
import dev.nightjar.mast.core.api.event.EventFilter
import dev.nightjar.mast.core.api.event.EventType
import dev.nightjar.mast.core.api.model.entity.BackupManifest
import dev.nightjar.mast.core.api.security.NjLog
import dev.nightjar.mast.core.api.store.BackupManifestStore
import dev.nightjar.mast.dal.api.model.CommandOutcome
import dev.nightjar.mast.dal.api.plugin.RefuseReason
import dev.nightjar.mast.enforcement.backup.BackupPartitionList
import dev.nightjar.mast.enforcement.backup.BackupSet
import dev.nightjar.mast.enforcement.backup.BackupValidity
import dev.nightjar.mast.enforcement.backup.BackupValidityReader
import dev.nightjar.mast.ui.protect.rules.modem.BackupPartition
import dev.nightjar.mast.ui.protect.rules.modem.ModemBackupExport
import dev.nightjar.mast.ui.protect.rules.modem.ModemBackupExporter
import dev.nightjar.mast.ui.protect.rules.modem.ModemExportFailure
import dev.nightjar.mast.ui.protect.rules.modem.ModemBackupFailure
import dev.nightjar.mast.ui.protect.rules.modem.ModemBackupRun
import dev.nightjar.mast.ui.protect.rules.modem.ModemBackupRunner
import dev.nightjar.mast.ui.protect.rules.modem.ModemBackupSync
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.cancelChildren
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import java.util.concurrent.atomic.AtomicBoolean
import javax.inject.Singleton
import kotlinx.coroutines.withTimeoutOrNull
import nightjar.contract.v1.NormalizedEvent

/**
 * [ModemBackupRunner] on the bridge backup job.
 *
 * A run:
 * 1. Takes the backup list of the device profile ([BackupPartitionList]). With no list, it stops:
 *    an unknown phone never guesses partition names.
 * 2. Starts the bridge backup job. The bridge copies every partition of the backup list of the same
 *    profile to its own backup folder. It only reads the partitions. Its time limit scales with the
 *    size of the backup.
 * 3. Waits for the job events of the bridge and shows the partitions and bytes done. It reads the
 *    status at the start, after the final event and after a new bridge connection. It stops
 *    waiting when the job passes its own time limit by [LIMIT_MARGIN_MS], or when [MAX_POLL_FAILURES]
 *    status reads in a row get no status. No timer polls.
 * 4. When the job is done, takes the backup that opens the guarded writer's gate from the status,
 *    and records one manifest per partition of the list in the backup store: partition, SHA-256,
 *    size, time, the location in the bridge backup folder and the modem build. Anything else records
 *    nothing.
 *
 * The run goes on in [scope] when the screen closes. One run at a time.
 */
class BridgeModemBackupRunner(
    private val partitions: BackupPartitionList,
    private val startJob: suspend () -> CommandOutcome,
    private val readStatus: suspend () -> CommandOutcome,
    private val store: BackupManifestStore,
    private val clock: () -> Long,
    private val scope: CoroutineScope,
    /** The events of the bridge backup job: each step and the final one. */
    private val jobEvents: Flow<NormalizedEvent>,
    /** One value after each new bridge connection (and app resume). The status is read then. */
    private val rereadOn: Flow<Unit>,
) : ModemBackupRunner {
    private val mutable = MutableStateFlow<ModemBackupRun?>(null)
    private val active = AtomicBoolean(false)

    override val state: StateFlow<ModemBackupRun?> = mutable.asStateFlow()

    override fun start() {
        if (!active.compareAndSet(false, true)) return
        scope.launch {
            try {
                mutable.value = run()
            } finally {
                active.set(false)
            }
        }
    }

    /** One run. Sets [state] to running, returns the final state. Never throws but cancellation. */
    internal suspend fun run(): ModemBackupRun {
        val names = safe { partitions.partitions() }.orEmpty()
        if (names.isEmpty()) return ModemBackupRun.Failed(ModemBackupFailure.NO_PARTITIONS)
        mutable.value = ModemBackupRun.Running(names)
        return coroutineScope {
            // The listeners start before the job, so no event of the job is missed. The newest
            // signal is kept: a final event is never lost behind a progress event.
            val signals = Channel<Signal>(Channel.CONFLATED)
            launch(start = CoroutineStart.UNDISPATCHED) {
                jobEvents.collect { event -> signalOf(event)?.let { signals.trySend(it) } }
            }
            launch(start = CoroutineStart.UNDISPATCHED) { rereadOn.collect { signals.trySend(Signal.Reread) } }
            try {
                waitForJob(names, signals)
            } finally {
                coroutineContext.cancelChildren()
            }
        }
    }

    private suspend fun waitForJob(names: List<String>, signals: Channel<Signal>): ModemBackupRun {
        val started = safe { startJob() } ?: CommandOutcome.Failed("start_failed")
        var status = BridgeBackupStatus.of(started) ?: run {
            NjLog.w("NightJarBackup", "Backup start not accepted: $started")
            return ModemBackupRun.Failed(outcomeFailure(started))
        }
        var failures = 0
        val waitStartMs = clock()
        var job = status.job
        // The job runs in the bridge. It sends an event for each step and a final event. The run
        // waits for the next event with one deadline (the job limit plus a margin): no poll. The
        // status is read at the start, after a final event and after a reconnect (a job can end
        // while the app is not connected).
        while (job.phase == BridgeBackupStatus.Phase.RUNNING) {
            mutable.value = runningState(names, job)
            val left = timeLeftMs(job, clock() - waitStartMs)
            if (left <= 0L) return ModemBackupRun.Failed(ModemBackupFailure.TIMEOUT)
            val signal = withTimeoutOrNull(left) { signals.receive() }
                ?: return ModemBackupRun.Failed(ModemBackupFailure.TIMEOUT)
            when (signal) {
                is Signal.Progress -> job = signal.applyTo(job, clock())
                Signal.Final, Signal.Reread -> {
                    val next = BridgeBackupStatus.of(safe { readStatus() } ?: CommandOutcome.Failed("status_failed"))
                    if (next == null) {
                        failures++
                        if (failures >= MAX_POLL_FAILURES) return ModemBackupRun.Failed(ModemBackupFailure.TIMEOUT)
                    } else {
                        failures = 0
                        status = next
                        job = next.job
                    }
                }
            }
        }
        return when (status.job.phase) {
            BridgeBackupStatus.Phase.DONE -> record(names, status)
            BridgeBackupStatus.Phase.FAILED -> ModemBackupRun.Failed(jobFailure(status.job.errorCode))
            // A job that ended before this start leaves its phase; IDLE means no job ran.
            BridgeBackupStatus.Phase.IDLE, BridgeBackupStatus.Phase.RUNNING ->
                ModemBackupRun.Failed(ModemBackupFailure.COPY_FAILED)
        }
    }

    /** What a backup job event or a reconnect tells the run. */
    internal sealed interface Signal {
        /** A step of the job: the new counts. */
        data class Progress(
            val partitionsDone: Int,
            val partitionsTotal: Int,
            val bytesDone: Long,
            val bytesTotal: Long,
            val limitMs: Long,
            val startedUnixMs: Long,
        ) : Signal {
            fun applyTo(job: BridgeBackupStatus.Job, nowMs: Long): BridgeBackupStatus.Job = job.copy(
                totalPartitions = partitionsTotal,
                donePartitions = partitionsDone,
                totalBytes = bytesTotal,
                doneBytes = bytesDone,
                limitMs = if (limitMs > 0L) limitMs else job.limitMs,
                startedUnixMs = if (startedUnixMs > 0L) startedUnixMs else job.startedUnixMs,
                elapsedMs = if (startedUnixMs > 0L) (nowMs - startedUnixMs).coerceAtLeast(0L) else job.elapsedMs,
            )
        }

        /** The job is over (done or failed): read the final status. */
        data object Final : Signal

        /** The bridge connection came back: read the status, the job can have ended meanwhile. */
        data object Reread : Signal
    }

    private suspend fun record(names: List<String>, status: BridgeBackupStatus): ModemBackupRun {
        val backup = status.backup ?: return ModemBackupRun.Failed(ModemBackupFailure.COPY_FAILED)
        val atMs = clock()
        val manifests = when (val rows = manifestsOf(names, backup, atMs)) {
            is Rows.Missing -> return ModemBackupRun.Failed(ModemBackupFailure.COPY_FAILED, rows.partition)
            is Rows.Ready -> rows.manifests
        }
        for (manifest in manifests) {
            safe { store.add(manifest) } ?: return ModemBackupRun.Failed(ModemBackupFailure.STORE_FAILED, manifest.partition)
        }
        val shown = manifests.map { BackupPartition(it.partition, it.sizeBytes, it.sha256, it.tsMs) }
        return ModemBackupRun.Done(shown.sortedBy { it.name }, atMs)
    }

    /** Runs [block]; an exception other than cancellation gives null. */
    private inline fun <T> safe(block: () -> T?): T? = try {
        block()
    } catch (e: CancellationException) {
        throw e
    } catch (_: Exception) {
        null
    }

    /** The manifest rows of a bridge backup, or the first partition that it lacks. */
    sealed interface Rows {
        data class Ready(val manifests: List<BackupManifest>) : Rows

        data class Missing(val partition: String) : Rows
    }

    companion object {
        /** The type of the generic event that the bridge sends for the backup job. */
        const val EVENT_TYPE: String = "backup_job"

        /** How long a run waits past the time limit of the bridge job before it stops waiting. */
        const val LIMIT_MARGIN_MS: Long = 30_000L

        /** Before the bridge knows the size, a run waits at most this long for the plan. */
        const val PLAN_WAIT_MS: Long = 120_000L

        /** Polls in a row without a status after which a run stops waiting. */
        const val MAX_POLL_FAILURES: Int = 5

        /** Marks a location in the bridge backup folder, which the app cannot read. */
        const val LOCATION_PREFIX: String = "bridge:"

        /** The running state for a job status. */
        fun runningState(names: List<String>, job: BridgeBackupStatus.Job): ModemBackupRun.Running =
            ModemBackupRun.Running(
                partitions = names,
                donePartitions = job.donePartitions.coerceIn(0, names.size),
                doneBytes = job.doneBytes,
                totalBytes = job.totalBytes,
            )

        /**
         * True when a run stops waiting: the job ran [LIMIT_MARGIN_MS] past its own limit, or it has
         * no limit yet after [PLAN_WAIT_MS] of waiting.
         */
        fun pastLimit(job: BridgeBackupStatus.Job, waitedMs: Long): Boolean = timeLeftMs(job, waitedMs) <= 0L

        /** The time that a run still waits for the next event of [job], from the limit and the margin. */
        fun timeLeftMs(job: BridgeBackupStatus.Job, waitedMs: Long): Long =
            if (job.limitMs > 0L) job.limitMs + LIMIT_MARGIN_MS - job.elapsedMs else PLAN_WAIT_MS - waitedMs

        /** The signal of a bridge event, or null for an event that is not a backup job event. */
        internal fun signalOf(event: NormalizedEvent): Signal? {
            val generic = event.generic_event ?: return null
            if (generic.type != EVENT_TYPE) return null
            val fields = generic.fields
            return when (fields["phase"]) {
                "done", "failed" -> Signal.Final
                "started", "progress" -> Signal.Progress(
                    partitionsDone = fields["partitions_done"]?.toIntOrNull() ?: 0,
                    partitionsTotal = fields["partitions_total"]?.toIntOrNull() ?: 0,
                    bytesDone = fields["bytes_done"]?.toLongOrNull() ?: 0L,
                    bytesTotal = fields["bytes_total"]?.toLongOrNull() ?: 0L,
                    limitMs = fields["limit_ms"]?.toLongOrNull() ?: 0L,
                    startedUnixMs = fields["started_unix_ms"]?.toLongOrNull() ?: 0L,
                )
                else -> null
            }
        }

        /** The failure of a start that gave no status. */
        fun outcomeFailure(outcome: CommandOutcome): ModemBackupFailure = when (outcome) {
            is CommandOutcome.Refused ->
                if (outcome.detail == BridgeReplyReasons.NOT_CONNECTED) ModemBackupFailure.BRIDGE_DOWN else ModemBackupFailure.REFUSED
            CommandOutcome.Timeout -> ModemBackupFailure.TIMEOUT
            CommandOutcome.Unsupported -> ModemBackupFailure.REFUSED
            is CommandOutcome.Failed, is CommandOutcome.Success -> ModemBackupFailure.COPY_FAILED
        }

        /** The failure for the error code of a failed bridge job. */
        fun jobFailure(errorCode: String): ModemBackupFailure = when (errorCode) {
            BridgeBackupStatus.ERROR_TIMEOUT -> ModemBackupFailure.TIMEOUT
            BridgeBackupStatus.ERROR_NO_SPACE -> ModemBackupFailure.NO_SPACE
            else -> ModemBackupFailure.COPY_FAILED
        }

        /**
         * One manifest per name in [names], in that order, from the entries of [backup]. The location
         * is `bridge:<folder>/<partition>.img`. A name without exactly one entry, or an entry that
         * the manifest model refuses, gives [Rows.Missing].
         */
        fun manifestsOf(names: List<String>, backup: BridgeBackupStatus.Backup, verifiedMs: Long): Rows {
            val manifests = names.map { name ->
                val entry = backup.entries.filter { it.partition == name }.singleOrNull() ?: return Rows.Missing(name)
                try {
                    BackupManifest(
                        partition = name,
                        sha256 = entry.sha256,
                        sizeBytes = entry.sizeBytes,
                        tsMs = backup.tsUnixMs,
                        location = LOCATION_PREFIX + backup.locationOf(name),
                        modemBuild = backup.modemBuild.trim().takeIf { it.isNotEmpty() },
                        verifiedMs = verifiedMs,
                    )
                } catch (_: IllegalArgumentException) {
                    return Rows.Missing(name)
                }
            }
            return Rows.Ready(manifests)
        }
    }
}

/**
 * [BackupValidityReader] on the bridge backup status.
 *
 * The bridge decides which backup opens the gate of its guarded writer: a complete manifest for the
 * current modem build, whose `modemst1` and `modemst2` copies it hashes again on each status. This
 * reader gives [BackupValidity.Valid] only for that backup, and only when it holds every partition
 * of the device profile backup list. So the enforcement check and the bridge gate agree.
 *
 * - No backup list in the profile: [BackupValidity.NoPartitions].
 * - No status (bridge down, refused, no answer, a payload that does not read): [BackupValidity.Unreadable].
 * - The modem did not report its build: [BackupValidity.BuildUnknown].
 * - No backup opens the gate: [BackupValidity.Missing].
 * - The gate backup lacks a partition of the list: [BackupValidity.Incomplete].
 */
class BridgeBackupValidityReader(
    private val partitions: BackupPartitionList,
    private val readStatus: suspend () -> CommandOutcome,
    private val clock: () -> Long,
) : BackupValidityReader {
    override suspend fun validity(): BackupValidity {
        val names = try {
            partitions.partitions()
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            emptyList()
        }
        if (names.isEmpty()) return BackupValidity.NoPartitions
        val outcome = try {
            readStatus()
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            return BackupValidity.Unreadable
        }
        val status = BridgeBackupStatus.of(outcome) ?: return BackupValidity.Unreadable
        return validityOf(names, status, clock())
    }

    companion object {
        /** The validity of [status] for the backup list [names]. */
        fun validityOf(names: List<String>, status: BridgeBackupStatus, nowMs: Long): BackupValidity {
            val backup = status.backup ?: return when (status.noBackupReason) {
                BridgeBackupStatus.REASON_BUILD_UNKNOWN -> BackupValidity.BuildUnknown
                else -> BackupValidity.Missing
            }
            return when (val rows = BridgeModemBackupRunner.manifestsOf(names, backup, nowMs)) {
                is BridgeModemBackupRunner.Rows.Missing -> BackupValidity.Incomplete(rows.partition)
                is BridgeModemBackupRunner.Rows.Ready -> BackupValidity.Valid(
                    BackupSet(modemBuild = backup.modemBuild, tsMs = backup.tsUnixMs, items = rows.manifests),
                )
            }
        }
    }
}

/**
 * [ModemBackupSync] on the bridge backup status: when the bridge has the backup that opens its
 * writer gate, each of its partition rows that the store does not have yet (same partition, hash
 * and time) is added. Nothing else changes; a status that does not read adds nothing and gives
 * false, so the screen shows the backup state as not known and not as "no backup".
 */
class BridgeModemBackupSync(
    private val validity: BackupValidityReader,
    private val store: BackupManifestStore,
) : ModemBackupSync {
    override suspend fun sync(): Boolean {
        val answer = validity.validity()
        // The bridge did not answer: the list may miss a backup that exists.
        if (answer == BackupValidity.Unreadable) return false
        val valid = answer as? BackupValidity.Valid ?: return true
        val known = store.list().map { Triple(it.partition, it.sha256, it.tsMs) }.toSet()
        for (item in valid.set.items) {
            if (Triple(item.partition, item.sha256, item.tsMs) !in known) store.add(item)
        }
        return true
    }
}

/**
 * [ModemBackupExporter] on the bridge export command: the bridge copies the newest complete backup
 * to the Download folder of the shared storage and answers the destination folder.
 *
 * After a copy, it asks the media scanner ([scan]) for the folder and its files, so the copies show
 * in Files and over USB. The bridge writes them as root, which the media store does not see by
 * itself. The file names are `manifest.json` and `<partition>.img` for each partition of the
 * profile backup list ([partitions]).
 */
class BridgeModemBackupExporter(
    private val send: suspend () -> CommandOutcome,
    private val partitions: () -> List<String> = { emptyList() },
    private val scan: (List<String>) -> Unit = {},
) : ModemBackupExporter {
    override suspend fun export(): ModemBackupExport {
        val result = resultOf(
            try {
                send()
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                CommandOutcome.Failed("export_failed")
            },
        )
        if (result is ModemBackupExport.Done) {
            try {
                scan(scanPaths(result.path, partitions()))
            } catch (_: RuntimeException) {
                // The copy is complete; a scan that fails only delays when the files show.
            }
        }
        return result
    }

    companion object {
        /** The copy result for a bridge outcome. */
        fun resultOf(outcome: CommandOutcome): ModemBackupExport = when (outcome) {
            is CommandOutcome.Success -> {
                val path = String(outcome.payload, Charsets.UTF_8).trim()
                if (path.isEmpty()) {
                    ModemBackupExport.Failed(ModemExportFailure.COPY_FAILED)
                } else {
                    ModemBackupExport.Done(path)
                }
            }
            // The bridge codes first: its own refusals also read as "not available" by reason.
            is CommandOutcome.Refused -> when {
                outcome.detail == NO_BACKUP -> ModemBackupExport.Failed(ModemExportFailure.NO_BACKUP)
                outcome.detail.startsWith(EXPORT_PREFIX) -> ModemBackupExport.Failed(ModemExportFailure.COPY_FAILED)
                outcome.reason == RefuseReason.NOT_AVAILABLE -> ModemBackupExport.Failed(ModemExportFailure.BRIDGE_DOWN)
                else -> ModemBackupExport.Failed(ModemExportFailure.COPY_FAILED)
            }
            CommandOutcome.Timeout -> ModemBackupExport.Failed(ModemExportFailure.TIMEOUT)
            is CommandOutcome.Failed, CommandOutcome.Unsupported -> ModemBackupExport.Failed(ModemExportFailure.COPY_FAILED)
        }

        /** The folder, `manifest.json` and one image per partition in the export [folder]. */
        fun scanPaths(folder: String, partitions: List<String>): List<String> {
            val dir = folder.trimEnd('/')
            return listOf(dir, "$dir/manifest.json") + partitions.distinct().map { "$dir/$it.img" }
        }

        private const val NO_BACKUP = "no_backup"
        private const val EXPORT_PREFIX = "export_"
    }
}

/** Binds the modem backup of the modem rules screen and the backup check to the bridge. */
@Module
@InstallIn(SingletonComponent::class)
object ModemBackupWiringModule {
    @Provides
    @Singleton
    fun modemBackupRunner(
        partitions: BackupPartitionList,
        commands: BridgeCommands,
        store: BackupManifestStore,
        bus: EventBus,
        resume: ResumeSignal,
        @AppStartScope scope: CoroutineScope,
    ): ModemBackupRunner = BridgeModemBackupRunner(
        partitions = partitions,
        startJob = { commands.startBackup(COMMAND_TIMEOUT_MS) },
        readStatus = { commands.backupStatus(COMMAND_TIMEOUT_MS) },
        store = store,
        clock = System::currentTimeMillis,
        scope = scope,
        jobEvents = bus.events(EventFilter(types = setOf(EventType.GENERIC))),
        // A new bridge session or an app resume: a job can have ended while the app was away.
        rereadOn = resume.generation.drop(1).map { },
    )

    @Provides
    @Singleton
    fun backupValidityReader(partitions: BackupPartitionList, commands: BridgeCommands): BackupValidityReader =
        BridgeBackupValidityReader(
            partitions = partitions,
            readStatus = { commands.backupStatus(COMMAND_TIMEOUT_MS) },
            clock = System::currentTimeMillis,
        )

    /**
     * The time limit of one start or status command. The bridge answers both at once; a status
     * hashes the two small `modemst` copies again and may read the modem build first.
     */
    @Provides
    @Singleton
    fun modemBackupSync(validity: BackupValidityReader, store: BackupManifestStore): ModemBackupSync =
        BridgeModemBackupSync(validity, store)

    @Provides
    @Singleton
    fun modemBackupExporter(
        @ApplicationContext context: Context,
        commands: BridgeCommands,
        partitions: BackupPartitionList,
    ): ModemBackupExporter = BridgeModemBackupExporter(
        send = { commands.exportBackup(EXPORT_TIMEOUT_MS) },
        partitions = { partitions.partitions() },
        scan = { paths -> MediaScannerConnection.scanFile(context, paths.toTypedArray(), null, null) },
    )

    private const val COMMAND_TIMEOUT_MS: Long = 15_000L

    /** The bridge copies about 800 MB; its own limit is 300 s, so the app waits a little longer. */
    private const val EXPORT_TIMEOUT_MS: Long = 330_000L
}
