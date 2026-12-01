package dev.nightjar.mast.backend.bridgeclient.command

import dev.nightjar.mast.backend.bridgeclient.ipc.BridgeReply
import dev.nightjar.mast.backend.bridgeclient.ipc.BridgeRequests
import dev.nightjar.mast.dal.api.model.CommandOutcome
import kotlinx.coroutines.flow.Flow
import nightjar.contract.v1.CapturePayload
import nightjar.contract.v1.DecodeCapturePayload
import nightjar.contract.v1.McfgDefaultsPayload
import nightjar.contract.v1.Command
import nightjar.contract.v1.EfsPathPayload
import nightjar.contract.v1.ExtAck
import nightjar.contract.v1.FirewallCommand
import nightjar.contract.v1.FirewallResult
import nightjar.contract.v1.FirewallRule
import nightjar.contract.v1.JournalMirror
import nightjar.contract.v1.MaskPayload
import nightjar.contract.v1.MaskSet
import nightjar.contract.v1.ModuleRequest
import nightjar.contract.v1.ModuleResult
import nightjar.contract.v1.PartitionPayload
import nightjar.contract.v1.ProbeReport
import nightjar.contract.v1.QmiRequestPayload
import nightjar.contract.v1.RestoreReport
import nightjar.contract.v1.SnapshotBegin
import nightjar.contract.v1.SnapshotItem
import nightjar.contract.v1.SnapshotRecord
import nightjar.contract.v1.SnapshotStatus
import nightjar.contract.v1.WriteRequest
import nightjar.contract.v1.WriteResult
import okio.ByteString
import okio.ByteString.Companion.toByteString
import java.io.IOException

/**
 * Typed bridge commands for the backends that need root.
 *
 * Each function sends one fixed command kind with its typed payload. There is no generic command
 * execution and no free-form command text. The bridge checks every command against its
 * allow-list, and refuses a command that changes state before its set-up is complete. The client
 * sends nothing while the bridge is down: the result is then [CommandOutcome.Refused] with
 * reason NOT_AVAILABLE.
 *
 * Commands that only read go out with `read_only` set, so the bridge refuses them when their
 * kind can change state.
 *
 * A time limit of 0 or less means the client default.
 */
class BridgeCommands(private val requests: BridgeRequests) {

    /** Modem software version. */
    suspend fun verno(timeoutMs: Long = 0L): CommandOutcome = read(Command.Kind.KIND_VERNO, timeoutMs)

    /** Modem extended build ID. */
    suspend fun extBuildId(timeoutMs: Long = 0L): CommandOutcome = read(Command.Kind.KIND_EXT_BUILD_ID, timeoutMs)

    /**
     * One read-only modem request. The bridge sends only requests on its allow-list.
     *
     * @param service Modem service number, 0 to 255.
     * @param msgId Message number, 0 to 65535.
     * @param tlvs Encoded request TLVs.
     */
    suspend fun qmiRequest(service: Int, msgId: Int, tlvs: ByteArray, timeoutMs: Long = 0L): CommandOutcome {
        if (service !in 0..MAX_QMI_SERVICE || msgId !in 0..MAX_QMI_MSG_ID) return invalidArgument()
        val payload = QmiRequestPayload(service = service, msg_id = msgId, tlvs = tlvs.toByteString())
        return read(Command.Kind.KIND_QMI_REQUEST, timeoutMs, payload.encodeByteString())
    }

    /**
     * Reads a modem file. The path must be on the bridge allow-list.
     *
     * @param maxBytes Read limit. 0 means the bridge default.
     */
    suspend fun efsRead(path: String, maxBytes: Int = 0, timeoutMs: Long = 0L): CommandOutcome {
        if (!isUsablePath(path) || maxBytes < 0) return invalidArgument()
        val payload = EfsPathPayload(path = path, max_bytes = maxBytes)
        return read(Command.Kind.KIND_EFS_READ, timeoutMs, payload.encodeByteString())
    }

    /** Reads the attributes of a modem file. */
    suspend fun efsStat(path: String, timeoutMs: Long = 0L): CommandOutcome {
        if (!isUsablePath(path)) return invalidArgument()
        return read(Command.Kind.KIND_EFS_STAT, timeoutMs, EfsPathPayload(path = path).encodeByteString())
    }

    /** Lists a modem file folder. */
    suspend fun efsList(dir: String, timeoutMs: Long = 0L): CommandOutcome {
        if (!isUsablePath(dir)) return invalidArgument()
        return read(Command.Kind.KIND_EFS_LIST, timeoutMs, EfsPathPayload(path = dir).encodeByteString())
    }

    /**
     * Applies a log mask. This changes the log mask of the modem, which the bridge restores on
     * exit and with [restoreMask].
     *
     * @param customMask Log codes for [MaskSet.MASK_SET_CUSTOM]. Empty for the other sets.
     */
    suspend fun applyMask(
        maskSet: MaskSet,
        customMask: ByteArray = ByteArray(0),
        timeoutMs: Long = 0L,
    ): CommandOutcome {
        if (!isUsableMask(maskSet, customMask)) return invalidArgument()
        val payload = MaskPayload(mask_set = maskSet, custom_mask = customMask.toByteString())
        return change(Command.Kind.KIND_MASK_APPLY, timeoutMs, payload.encodeByteString())
    }

    /** Restores the log mask that was active before the bridge started. */
    suspend fun restoreMask(timeoutMs: Long = 0L): CommandOutcome = change(Command.Kind.KIND_MASK_RESTORE, timeoutMs)

    /** Probes the device. On success the payload is a ProbeReport. See [probeReport]. */
    suspend fun probe(timeoutMs: Long = 0L): CommandOutcome = read(Command.Kind.KIND_PROBE, timeoutMs)

    /**
     * Starts a log capture.
     *
     * @param maxTimeMs The bridge stops the capture after this time. 0 means the bridge default.
     * @param maxBytes The bridge stops the capture at this size. 0 means the bridge default.
     */
    suspend fun startCapture(
        maskSet: MaskSet,
        customMask: ByteArray = ByteArray(0),
        maxTimeMs: Int = 0,
        maxBytes: Long = 0L,
        timeoutMs: Long = 0L,
    ): CommandOutcome {
        if (!isUsableMask(maskSet, customMask) || maxTimeMs < 0 || maxBytes < 0L) return invalidArgument()
        val payload = CapturePayload(
            mask_set = maskSet,
            custom_mask = customMask.toByteString(),
            max_time_ms = maxTimeMs,
            max_bytes = maxBytes,
        )
        return change(Command.Kind.KIND_CAPTURE_START, timeoutMs, payload.encodeByteString())
    }

    /** Stops the active log capture. */
    suspend fun stopCapture(timeoutMs: Long = 0L): CommandOutcome = change(Command.Kind.KIND_CAPTURE_STOP, timeoutMs)

    /**
     * Starts the bridge backup job of the whole backup list. The partition must be on that list.
     * The bridge answers at once with the backup status. See [startBackup].
     */
    suspend fun partitionBackup(partition: String, timeoutMs: Long = 0L): CommandOutcome {
        if (!isUsableName(partition)) return invalidArgument()
        val payload = PartitionPayload(partition = partition).encodeByteString()
        return change(Command.Kind.KIND_PARTITION_BACKUP, timeoutMs, payload)
    }

    /**
     * Starts the bridge backup job, which copies every partition of the backup list of the device
     * profile to the bridge backup folder. The bridge only reads the partitions. It answers at once;
     * a start while a job runs gives the status of that job. On success the payload is the backup
     * status: see [BridgeBackupStatus.of].
     */
    suspend fun startBackup(timeoutMs: Long = 0L): CommandOutcome =
        change(Command.Kind.KIND_PARTITION_BACKUP, timeoutMs, PartitionPayload(partition = "").encodeByteString())

    /**
     * The backup status: the progress of the backup job and the backup that opens the guarded
     * writer's gate now. Only reads. On success the payload is for [BridgeBackupStatus.of].
     */
    suspend fun backupStatus(timeoutMs: Long = 0L): CommandOutcome =
        read(Command.Kind.KIND_PARTITION_HASH, timeoutMs, PartitionPayload(partition = "").encodeByteString())

    /**
     * Copies the newest complete backup to Download/NightJar/ in the shared storage. On success the
     * payload is the destination folder path as UTF-8 text. A copy of about 800 MB takes some time,
     * so give a long time limit.
     */
    suspend fun exportBackup(timeoutMs: Long = 0L): CommandOutcome = change(Command.Kind.KIND_BACKUP_EXPORT, timeoutMs)

    /**
     * Decodes the modem log capture (QMDL) in [inputPath] offline. The file must be a plain file in
     * the folder `no_backup/replay_decode` of the app data folder. The bridge writes the events
     * next to it and answers where. It runs only while research mode is on. On success the payload
     * is for [BridgeCaptureDecode.of].
     *
     * @param maxEvents The most events to write, or 0 for the bridge default.
     */
    suspend fun decodeCapture(inputPath: String, maxEvents: Int = 0, timeoutMs: Long = 0L): CommandOutcome {
        if (inputPath.isEmpty() || inputPath.length > MAX_CAPTURE_PATH || maxEvents < 0) return invalidArgument()
        val payload = DecodeCapturePayload(input_path = inputPath, max_events = maxEvents)
        // The command changes no modem state, but it writes a file, so the bridge counts it as a
        // state change and refuses it when read_only is set. It goes out with read_only false.
        return change(Command.Kind.KIND_DECODE_CAPTURE, timeoutMs, payload.encodeByteString())
    }

    /**
     * Reads the carrier default of modem files from the carrier configuration image of the active
     * modem configuration [configId]. The bridge reads the image below the image folders of the
     * device profile, so a phone whose profile has none answers "unsupported". It changes nothing
     * on the phone. On success the payload is for [BridgeMcfgDefaults.of].
     *
     * @param paths The modem files to look up, at most [MAX_MCFG_PATHS].
     * @param altIds Other names of the same configuration (its description text, its four-byte
     *   version number in little endian order), at most 4. The image matches any of them.
     */
    suspend fun mcfgDefaults(
        configId: ByteArray,
        paths: List<String>,
        altIds: List<ByteArray> = emptyList(),
        timeoutMs: Long = 0L,
    ): CommandOutcome {
        if (configId.isEmpty() || configId.size > MAX_MCFG_ID || paths.isEmpty() || paths.size > MAX_MCFG_PATHS) {
            return invalidArgument()
        }
        if (paths.any { !it.startsWith('/') || !isUsablePath(it) }) return invalidArgument()
        if (altIds.size > MAX_MCFG_ALT_IDS || altIds.any { it.isEmpty() || it.size > MAX_MCFG_ID }) return invalidArgument()
        val payload = McfgDefaultsPayload(
            config_id = configId.toByteString(),
            paths = paths,
            alt_ids = altIds.map { it.toByteString() },
        )
        return read(Command.Kind.KIND_MCFG_DEFAULTS, timeoutMs, payload.encodeByteString())
    }

    /**
     * Calculates the SHA-256 of a live partition of the backup list. On success the payload is the
     * size as 8 bytes little-endian, then the 32-byte SHA-256.
     */
    suspend fun partitionHash(partition: String, timeoutMs: Long = 0L): CommandOutcome {
        if (!isUsableName(partition)) return invalidArgument()
        val payload = PartitionPayload(partition = partition).encodeByteString()
        return read(Command.Kind.KIND_PARTITION_HASH, timeoutMs, payload)
    }

    /** State of the modem processor. */
    suspend fun remoteprocState(timeoutMs: Long = 0L): CommandOutcome =
        read(Command.Kind.KIND_REMOTEPROC_STATE, timeoutMs)

    /** Processes that have the modem sockets open. */
    suspend fun socketAudit(timeoutMs: Long = 0L): CommandOutcome = read(Command.Kind.KIND_SOCKET_AUDIT, timeoutMs)

    /** Allowed network types of each SIM. */
    suspend fun networkTypeGet(timeoutMs: Long = 0L): CommandOutcome =
        read(Command.Kind.KIND_NETWORK_TYPE_GET, timeoutMs)

    /** Ring buffer counters. */
    suspend fun ringStats(timeoutMs: Long = 0L): CommandOutcome = read(Command.Kind.KIND_RING_STATS, timeoutMs)

    /** Copies the enforcement journal to the bridge. */
    suspend fun journalSync(mirror: JournalMirror, timeoutMs: Long = 0L): CommandOutcome =
        change(Command.Kind.KIND_JOURNAL_SYNC, timeoutMs, mirror.encodeByteString())

    /**
     * Starts or completes the stock snapshot of one scope: the global scope, or the SIM in
     * [simSlot]. [frameworkItems] hold the values that only the app can read. [simSerialDigits]
     * holds the SIM serial number, only for a SIM scope on a chipset where the bridge cannot read
     * it. The bridge makes the SIM key from it at once and keeps only the key.
     */
    suspend fun snapshotBegin(
        scope: SnapshotBegin.Scope,
        simSlot: Int,
        frameworkItems: List<SnapshotItem>,
        simSerialDigits: ByteString = ByteString.EMPTY,
        timeoutMs: Long = 0L,
    ): BridgeReply<SnapshotStatus> = requests.sendSnapshotBegin(
        SnapshotBegin(
            scope = scope,
            sim_slot = simSlot,
            framework_items = frameworkItems,
            sim_serial_digits = simSerialDigits,
        ),
        timeoutMs,
    )

    /**
     * Records the value of one setting before NightJar changes it. [simSlot] is -1 for a setting
     * that is not tied to a SIM. The change goes on whatever the answer is. A prior counts as saved only
     * when the answer is OK and its error code is empty; otherwise the caller reports "old value not saved".
     */
    suspend fun snapshotRecord(
        txnId: Long,
        item: SnapshotItem,
        simSlot: Int,
        timeoutMs: Long = 0L,
    ): BridgeReply<ExtAck> = requests.sendSnapshotRecord(
        SnapshotRecord(txn_id = txnId, item = item, sim_slot = simSlot),
        timeoutMs,
    )

    /** The state of the snapshot. It never starts a snapshot. */
    suspend fun snapshotStatus(timeoutMs: Long = 0L): BridgeReply<SnapshotStatus> =
        requests.sendSnapshotStatus(timeoutMs)

    /** Stops the bridge. */
    suspend fun shutdownBridge(timeoutMs: Long = 0L): CommandOutcome = change(Command.Kind.KIND_SHUTDOWN, timeoutMs)

    /**
     * Sends one write of an enforcement journal transaction. Only the guarded writer of the
     * enforcement journal calls this.
     *
     * [BridgeReply.Unknown] means the modem value is unknown: read it back or restore it.
     */
    suspend fun write(request: WriteRequest, timeoutMs: Long = 0L): BridgeReply<WriteResult> =
        requests.sendWrite(request, timeoutMs)

    /**
     * Restores every open journal entry. The bridge accepts it in every phase after `HelloAck`.
     */
    suspend fun restoreAll(timeoutMs: Long = 0L): BridgeReply<RestoreReport> = requests.sendRestoreAll(timeoutMs)

    /** Restore reports that the bridge sends on its own right after a session starts. */
    val unsolicitedRestoreReports: Flow<RestoreReport> get() = requests.unsolicitedRestoreReports

    /** The telemetry firewall rules in force. Only reads. */
    suspend fun firewallList(timeoutMs: Long = 0L): BridgeReply<FirewallResult> = requests.sendFirewall(
        FirewallCommand(version = FIREWALL_VERSION, op = FirewallCommand.Op.OP_LIST),
        timeoutMs,
    )

    /**
     * Makes the telemetry firewall block all traffic of exactly [uids], in journal transaction
     * [txnId]. Each uid must be an app uid; the bridge refuses any other. Nothing is sent without
     * a transaction or with more than [MAX_FIREWALL_RULES] uids.
     *
     * [BridgeReply.Unknown] means the rules are unknown: list them again.
     */
    suspend fun firewallReplace(uids: Set<Int>, txnId: Long, timeoutMs: Long = 0L): BridgeReply<FirewallResult> {
        if (uids.size > MAX_FIREWALL_RULES || uids.any { it < 0 }) {
            return BridgeReply.NotSent(INVALID_ARGUMENT)
        }
        val rules = uids.sorted().map {
            FirewallRule(uid = it, network = FirewallRule.Network.NETWORK_ANY, action = FirewallRule.Action.ACTION_BLOCK)
        }
        return requests.sendFirewall(
            FirewallCommand(version = FIREWALL_VERSION, txn_id = txnId, op = FirewallCommand.Op.OP_REPLACE, rules = rules),
            timeoutMs,
        )
    }

    /**
     * Removes every telemetry rule that NightJar added, in journal transaction [txnId]. The bridge
     * accepts it in every phase after `HelloAck`.
     */
    suspend fun firewallClear(txnId: Long, timeoutMs: Long = 0L): BridgeReply<FirewallResult> = requests.sendFirewall(
        FirewallCommand(version = FIREWALL_VERSION, txn_id = txnId, op = FirewallCommand.Op.OP_CLEAR),
        timeoutMs,
    )

    private suspend fun read(
        kind: Command.Kind,
        timeoutMs: Long,
        payload: ByteString = ByteString.EMPTY,
    ): CommandOutcome = CommandOutcomes.fromReply(
        requests.sendCommand(kind, payload, timeoutMs, readOnly = true),
        changesState = false,
    )

    private suspend fun change(
        kind: Command.Kind,
        timeoutMs: Long,
        payload: ByteString = ByteString.EMPTY,
    ): CommandOutcome = CommandOutcomes.fromReply(
        requests.sendCommand(kind, payload, timeoutMs, readOnly = false),
        changesState = true,
    )

    companion object {
        /** Detail of a call with a value that the protocol cannot carry. Nothing was sent. */
        const val INVALID_ARGUMENT: String = "invalid_argument"

        /** The `FirewallCommand` message version that this client sends. */
        const val FIREWALL_VERSION: Int = 1

        /** The most uids in one firewall replace. The bridge refuses more. */
        const val MAX_FIREWALL_RULES: Int = 128

        private const val MAX_CAPTURE_PATH = 512
        private const val MAX_MCFG_ID = 255
        private const val MAX_MCFG_ALT_IDS = 4

        /** The most modem files in one [mcfgDefaults] call. */
        const val MAX_MCFG_PATHS = 64
        private const val MAX_QMI_SERVICE = 0xFF
        private const val MAX_QMI_MSG_ID = 0xFFFF
        private const val MAX_PATH_CHARS = 1024
        private const val MAX_NAME_CHARS = 64

        private fun invalidArgument(): CommandOutcome = CommandOutcome.Failed(INVALID_ARGUMENT)

        private fun isUsablePath(path: String): Boolean =
            path.isNotEmpty() && path.length <= MAX_PATH_CHARS && path.none { it == '\u0000' }

        private fun isUsableName(name: String): Boolean =
            name.isNotEmpty() && name.length <= MAX_NAME_CHARS && name.none { it == '\u0000' || it == '/' }

        private fun isUsableMask(maskSet: MaskSet, customMask: ByteArray): Boolean = when (maskSet) {
            MaskSet.MASK_SET_UNSPECIFIED -> false
            MaskSet.MASK_SET_CUSTOM -> customMask.isNotEmpty()
            MaskSet.MASK_SET_MINIMAL,
            MaskSet.MASK_SET_STANDARD,
            MaskSet.MASK_SET_RESEARCH,
            -> customMask.isEmpty()
        }

        /**
         * Decodes the ProbeReport of a successful [probe]. Returns null for any other outcome
         * or for a payload that is not a valid ProbeReport. It never throws.
         */
        fun probeReport(outcome: CommandOutcome): ProbeReport? {
            if (outcome !is CommandOutcome.Success) return null
            return try {
                ProbeReport.ADAPTER.decode(outcome.payload)
            } catch (_: IOException) {
                null
            } catch (_: IllegalArgumentException) {
                null
            } catch (_: IllegalStateException) {
                null
            }
        }
    }
}
