package dev.nightjar.mast.backend.bridgeclient.ipc

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow
import nightjar.contract.v1.BackupRequest
import nightjar.contract.v1.BackupResult
import nightjar.contract.v1.Command
import nightjar.contract.v1.CommandResult
import nightjar.contract.v1.ExtAck
import nightjar.contract.v1.FileRead
import nightjar.contract.v1.FileReadResult
import nightjar.contract.v1.FirewallCommand
import nightjar.contract.v1.FirewallResult
import nightjar.contract.v1.ModuleRequest
import nightjar.contract.v1.ModuleResult
import nightjar.contract.v1.NormalizedEvent
import nightjar.contract.v1.OfflineDecodeRequest
import nightjar.contract.v1.OfflineDecodeResult
import nightjar.contract.v1.QmdlChunk
import nightjar.contract.v1.QmdlWindowRequest
import nightjar.contract.v1.RawFrameRead
import nightjar.contract.v1.RawFrameReadResult
import nightjar.contract.v1.RestoreReport
import nightjar.contract.v1.SnapshotBegin
import nightjar.contract.v1.SnapshotRecord
import nightjar.contract.v1.SnapshotStatus
import nightjar.contract.v1.SystemCommand
import nightjar.contract.v1.SystemCommandResult
import nightjar.contract.v1.RingClear
import nightjar.contract.v1.RingDrain
import nightjar.contract.v1.RingEvents
import nightjar.contract.v1.RingReplay
import nightjar.contract.v1.WriteRequest
import nightjar.contract.v1.WriteResult
import okio.ByteString

/**
 * Requests to the bridge that get one answer each.
 *
 * There is no generic command execution: a command is one of the fixed kinds of the protocol,
 * and the bridge checks each one against its allow-list. Typed helpers for other backends are in
 * the command package.
 */
interface BridgeRequests {
    /**
     * Sends one command and waits for its `CommandResult`.
     *
     * The command goes out only while the connection is up. While the bridge is down, nothing is
     * sent and the answer is [BridgeReply.NotSent].
     *
     * @param timeoutMs Time limit for the bridge. 0 or less means the client default.
     * @param readOnly True asks the bridge to refuse a kind that can change state.
     */
    suspend fun sendCommand(
        kind: Command.Kind,
        payload: ByteString,
        timeoutMs: Long,
        readOnly: Boolean,
    ): BridgeReply<CommandResult>

    /**
     * Sends one write of an enforcement journal transaction and waits for its `WriteResult`.
     *
     * [BridgeReply.Unknown] means the request went out but no answer came. The modem value is
     * then unknown: the caller must read it back or restore it, never treat it as unchanged.
     */
    suspend fun sendWrite(request: WriteRequest, timeoutMs: Long): BridgeReply<WriteResult>

    /**
     * Asks the bridge to restore every open journal entry, and waits for the `RestoreReport`.
     *
     * The bridge accepts it in every phase after `HelloAck`. [BridgeReply.Unknown] means
     * the result is unknown: the caller must ask again after the next connection.
     */
    suspend fun sendRestoreAll(timeoutMs: Long): BridgeReply<RestoreReport>

    /**
     * Restore reports that the bridge sends on its own, with request ID 0, right after a session
     * starts: the bridge restored open journal entries of an earlier run. No `sendRestoreAll`
     * waits for such a report. A client that does not get them gives an empty flow.
     */
    val unsolicitedRestoreReports: Flow<RestoreReport> get() = emptyFlow()

    /**
     * Asks the bridge to copy the partitions of [request] to its backup folder, and waits for the
     * `BackupResult`. The bridge only reads the partitions. It checks each name against the backup
     * list of the device profile.
     *
     * [BridgeReply.Unknown] means the result is unknown: the caller must not record a backup.
     * A transport that has no backup path answers [BridgeReply.NotSent] with
     * [BridgeReplyReasons.UNKNOWN_KIND].
     *
     * @param timeoutMs Time limit for the answer. 0 or less means the client default.
     */
    suspend fun sendBackup(request: BackupRequest, timeoutMs: Long): BridgeReply<BackupResult> =
        BridgeReply.NotSent(BridgeReplyReasons.UNKNOWN_KIND)

    /**
     * Sends one telemetry firewall command and waits for its `FirewallResult`. The client sets
     * the request ID.
     *
     * `OP_LIST` only reads. `OP_REPLACE` and `OP_CLEAR` need a journal transaction; without one
     * nothing is sent ([BridgeReplyReasons.NO_TXN]). `OP_REPLACE` goes out only after the complete
     * set-up, like a write. `OP_CLEAR` puts back the stock firewall, so like a restore it
     * goes out in every phase after `HelloAck`. [BridgeReply.Unknown] means the rules are unknown:
     * the caller must list them again.
     *
     * A client without the firewall message answers [BridgeReply.NotSent] with
     * [BridgeReplyReasons.UNSUPPORTED].
     */
    suspend fun sendFirewall(command: FirewallCommand, timeoutMs: Long): BridgeReply<FirewallResult> =
        BridgeReply.NotSent(BridgeReplyReasons.UNSUPPORTED)

    /**
     * Sends one boot module request (an overlay, a downloader firewall grant or a module action)
     * and waits for its `ModuleResult`. The client sets the request ID. It goes out only after the
     * complete set-up. [BridgeReply.Unknown] means the outcome is unknown.
     *
     * A client without the message answers [BridgeReply.NotSent] with
     * [BridgeReplyReasons.UNSUPPORTED].
     */
    suspend fun sendModule(request: ModuleRequest, timeoutMs: Long): BridgeReply<ModuleResult> =
        BridgeReply.NotSent(BridgeReplyReasons.UNSUPPORTED)

    /**
     * Sends one fixed system command and waits for its `SystemCommandResult`. The client sets the
     * request ID. A command that changes state needs a journal transaction: a [SystemCommand.txn_id]
     * of 0 sends nothing ([BridgeReplyReasons.NO_TXN]). It goes out only after the complete set-up.
     * [BridgeReply.Unknown] means the outcome is unknown.
     *
     * A client without the message answers [BridgeReply.NotSent] with
     * [BridgeReplyReasons.UNSUPPORTED].
     */
    suspend fun sendSystemCommand(command: SystemCommand, timeoutMs: Long): BridgeReply<SystemCommandResult> =
        BridgeReply.NotSent(BridgeReplyReasons.UNSUPPORTED)

    /**
     * Reads raw frames from the bridge raw data ring by their references and waits for the
     * `RawFrameReadResult`. The client sets the request ID. It only reads, so it goes out in every
     * phase after `HelloAck`.
     *
     * The bridge answers one request with as many items as fit in its byte budget
     * ([BridgeClient.RAW_READ_BYTE_BUDGET]). The client asks again for the references that got no
     * item, and joins the items, so the answer has one item for each reference of [request]. A
     * reference that the bridge never answers comes back as an item with
     * `EXT_STATUS_NOT_FOUND`. A caller that reads large frames should pass fewer references: the
     * number of round trips grows with the total size of the frames.
     *
     * A client without the message answers [BridgeReply.NotSent] with
     * [BridgeReplyReasons.UNSUPPORTED].
     */
    suspend fun sendRawFrameRead(request: RawFrameRead, timeoutMs: Long): BridgeReply<RawFrameReadResult> =
        BridgeReply.NotSent(BridgeReplyReasons.UNSUPPORTED)

    /**
     * Asks the bridge for the modem log of a time window and waits for every `QmdlChunk` of the
     * answer, up to the chunk with `last` set (or a chunk with an error status). The chunks come in
     * order. The client sets the request ID. It only reads, so it goes out in every phase after
     * `HelloAck`.
     *
     * A client without the message answers [BridgeReply.NotSent] with
     * [BridgeReplyReasons.UNSUPPORTED].
     */
    suspend fun sendQmdlWindow(request: QmdlWindowRequest, timeoutMs: Long): BridgeReply<List<QmdlChunk>> =
        BridgeReply.NotSent(BridgeReplyReasons.UNSUPPORTED)

    /**
     * Asks the bridge to send the events of its ring buffer again, one window of sequence numbers
     * at a time. Each part goes to [onEvents], in order, while the replay runs, and the next window
     * is asked for only after [onEvents] returned for the last part of the one before. So a slow
     * consumer holds back the replay only: live event batches keep flowing, and a large ring is
     * never held in memory. The range ends at the newest sequence number the client knows; later
     * events come through the live stream.
     *
     * The answer is a last part (no events) with the status and the total `missing` count, or the
     * error part of a window that failed. [BridgeReply.Unknown] means the replay did not finish.
     * The client sets the request IDs. `timeoutMs` is the longest wait for the bridge between two
     * parts (0 or less: the client default); the time in [onEvents] does not count.
     *
     * A client without the message answers [BridgeReply.NotSent] with
     * [BridgeReplyReasons.UNSUPPORTED].
     */
    suspend fun sendRingReplay(
        request: RingReplay,
        timeoutMs: Long,
        onEvents: suspend (List<NormalizedEvent>) -> Unit,
    ): BridgeReply<RingEvents> = BridgeReply.NotSent(BridgeReplyReasons.UNSUPPORTED)

    /**
     * Asks the bridge to remove events from its ring buffer and waits for the `ExtAck`. The client
     * sets the request ID. [BridgeReply.Unknown] means the outcome is unknown.
     *
     * A client without the message answers [BridgeReply.NotSent] with
     * [BridgeReplyReasons.UNSUPPORTED].
     */
    suspend fun sendRingClear(request: RingClear, timeoutMs: Long): BridgeReply<ExtAck> =
        BridgeReply.NotSent(BridgeReplyReasons.UNSUPPORTED)

    /**
     * Starts or completes the stock snapshot of one scope and waits for the `SnapshotStatus`. The
     * client sets the request ID. [BridgeReply.Unknown] means the outcome is unknown.
     *
     * A client without the message answers [BridgeReply.NotSent] with
     * [BridgeReplyReasons.UNSUPPORTED].
     */
    suspend fun sendSnapshotBegin(request: SnapshotBegin, timeoutMs: Long): BridgeReply<SnapshotStatus> =
        BridgeReply.NotSent(BridgeReplyReasons.UNSUPPORTED)

    /**
     * Records the value of one setting before NightJar changes it and waits for the `ExtAck`. The
     * client sets the request ID. The change goes on whatever the answer is. A prior counts as saved
     * only when the answer is OK and its error code is empty; otherwise the caller reports "old
     * value not saved".
     *
     * A client without the message answers [BridgeReply.NotSent] with
     * [BridgeReplyReasons.UNSUPPORTED].
     */
    suspend fun sendSnapshotRecord(request: SnapshotRecord, timeoutMs: Long): BridgeReply<ExtAck> =
        BridgeReply.NotSent(BridgeReplyReasons.UNSUPPORTED)

    /**
     * Asks for the state of the snapshot and waits for the `SnapshotStatus`. It never starts a
     * snapshot. The client sets the request ID.
     *
     * A client without the message answers [BridgeReply.NotSent] with
     * [BridgeReplyReasons.UNSUPPORTED].
     */
    suspend fun sendSnapshotStatus(timeoutMs: Long): BridgeReply<SnapshotStatus> =
        BridgeReply.NotSent(BridgeReplyReasons.UNSUPPORTED)

    /**
     * Asks the bridge for the events of the crash snapshots, from `from_seq`. Each part goes to
     * [onEvents] in order. The answer is the last part, or the error part, or why there is none.
     * It is never used for live catch-up (that is `Subscribe.from_seq`). `timeoutMs` is the longest
     * wait for the bridge between two parts (0 or less: the client default). The client sets the
     * request ID.
     *
     * A client without the message answers [BridgeReply.NotSent] with
     * [BridgeReplyReasons.UNSUPPORTED].
     */
    suspend fun sendRingDrain(
        request: RingDrain,
        timeoutMs: Long,
        onEvents: suspend (List<NormalizedEvent>) -> Unit,
    ): BridgeReply<RingEvents> = BridgeReply.NotSent(BridgeReplyReasons.UNSUPPORTED)

    /**
     * Reads part of a file that the bridge allow-list names. It only reads. A path that is not on
     * the allow-list answers `EXT_STATUS_REFUSED`. The client sets the request ID.
     *
     * A client without the message answers [BridgeReply.NotSent] with
     * [BridgeReplyReasons.UNSUPPORTED].
     */
    suspend fun sendFileRead(request: FileRead, timeoutMs: Long): BridgeReply<FileReadResult> =
        BridgeReply.NotSent(BridgeReplyReasons.UNSUPPORTED)

    /**
     * Sends an imported modem log file to the bridge for decoding without the radio. [chunks] are
     * the pieces of the file in order (a piece above the frame budget is cut into frames, and the
     * last frame carries `last`). Each answer part goes to [onResult] in order. The answer is the
     * last part, or the error part, or why there is none. `timeoutMs` is the longest wait for the
     * bridge between two parts (0 or less: the client default). The client sets the request ID.
     *
     * A client without the message answers [BridgeReply.NotSent] with
     * [BridgeReplyReasons.UNSUPPORTED].
     */
    suspend fun sendOfflineDecode(
        format: OfflineDecodeRequest.Format,
        chunks: Flow<ByteString>,
        timeoutMs: Long,
        onResult: suspend (OfflineDecodeResult) -> Unit,
    ): BridgeReply<OfflineDecodeResult> = BridgeReply.NotSent(BridgeReplyReasons.UNSUPPORTED)
}

/** Answer of one bridge request. */
sealed interface BridgeReply<out T> {
    /** The bridge answered. */
    data class Answered<out T>(val value: T) : BridgeReply<T>

    /**
     * The request did not go to the bridge, so it had no effect.
     *
     * @property reason One of [BridgeReplyReasons].
     */
    data class NotSent(val reason: String) : BridgeReply<Nothing>

    /**
     * The request went to the bridge, or maybe went, but no answer came. Its effect is unknown.
     *
     * @property reason One of [BridgeReplyReasons].
     */
    data class Unknown(val reason: String) : BridgeReply<Nothing>
}

/** Reasons of [BridgeReply.NotSent] and [BridgeReply.Unknown]. */
object BridgeReplyReasons {
    /** No connection with complete set-up exists. */
    const val NOT_CONNECTED: String = "bridge_not_connected"

    /** Too many requests wait for an answer. */
    const val TOO_MANY_PENDING: String = "too_many_pending"

    /** The send queue is full. */
    const val QUEUE_FULL: String = "queue_full"

    /** The encoded request is larger than the frame limit. */
    const val FRAME_TOO_LARGE: String = "frame_too_large"

    /** The kind is not a valid command kind. */
    const val UNKNOWN_KIND: String = "unknown_kind"

    /** The write has no journal transaction. */
    const val NO_TXN: String = "no_txn"

    /** A write of the same transaction waits for its answer. */
    const val TXN_PENDING: String = "txn_pending"

    /** No answer came in time. */
    const val TIMEOUT: String = "timeout"

    /** The connection ended before the answer came. */
    const val CONNECTION_LOST: String = "connection_lost"

    /** This client cannot send the request. */
    const val UNSUPPORTED: String = "unsupported"
}

/**
 * Requests that wait for an answer on one connection, with a limit on their number.
 *
 * After [closeAll], no request can register, so no caller waits for a connection that ended.
 */
internal class PendingReplies<R>(private val limit: Int) {
    private val lock = Any()
    private val waiting = HashMap<Long, CompletableDeferred<R>>()
    private var closed = false

    /**
     * Result of [register]: exactly one of [deferred] and [refusal] is set.
     *
     * @property deferred The request waits with this deferred.
     * @property refusal Why the request cannot wait, one of [BridgeReplyReasons].
     */
    class Registration<T>(val deferred: CompletableDeferred<T>?, val refusal: String?)

    fun register(key: Long, duplicateReason: String): Registration<R> = synchronized(lock) {
        when {
            closed -> Registration(null, BridgeReplyReasons.NOT_CONNECTED)
            waiting.containsKey(key) -> Registration(null, duplicateReason)
            waiting.size >= limit -> Registration(null, BridgeReplyReasons.TOO_MANY_PENDING)
            else -> {
                val deferred = CompletableDeferred<R>()
                waiting[key] = deferred
                Registration(deferred, null)
            }
        }
    }

    /** Completes the request with [key]. Returns false when no request waits with that key. */
    fun complete(key: Long, value: R): Boolean {
        val deferred = synchronized(lock) { waiting.remove(key) } ?: return false
        deferred.complete(value)
        return true
    }

    /** Removes the request when it still waits with [deferred]. Returns false otherwise. */
    fun remove(key: Long, deferred: CompletableDeferred<R>): Boolean = synchronized(lock) {
        if (waiting[key] === deferred) {
            waiting.remove(key)
            true
        } else {
            false
        }
    }

    /** Number of waiting requests. */
    fun size(): Int = synchronized(lock) { waiting.size }

    /** True while a request with [key] waits for its answer. */
    fun isWaiting(key: Long): Boolean = synchronized(lock) { waiting.containsKey(key) }

    /** Completes every waiting request with [value] and refuses new ones. */
    fun closeAll(value: R) {
        val all = synchronized(lock) {
            closed = true
            val copy = waiting.values.toList()
            waiting.clear()
            copy
        }
        all.forEach { it.complete(value) }
    }
}
