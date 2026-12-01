package dev.nightjar.mast.backend.bridgeclient.command

import dev.nightjar.mast.backend.bridgeclient.ipc.BridgeReply
import dev.nightjar.mast.backend.bridgeclient.ipc.BridgeReplyReasons
import dev.nightjar.mast.dal.api.capability.CapabilityId
import dev.nightjar.mast.dal.api.model.CommandOutcome
import dev.nightjar.mast.dal.api.model.ExpectPrev
import dev.nightjar.mast.dal.api.model.NvAllowListEntry
import dev.nightjar.mast.dal.api.model.NvEntry
import dev.nightjar.mast.dal.api.model.NvReadResult
import dev.nightjar.mast.dal.api.model.NvStat
import dev.nightjar.mast.dal.api.plugin.CORE_API_LEVEL
import dev.nightjar.mast.dal.api.plugin.ControlResult
import dev.nightjar.mast.dal.api.plugin.PluginMeta
import dev.nightjar.mast.dal.api.plugin.RefuseReason
import dev.nightjar.mast.dal.api.plugin.TxnId
import dev.nightjar.mast.dal.api.provider.NvStore
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import nightjar.contract.v1.RestoreReport
import nightjar.contract.v1.WriteRequest
import nightjar.contract.v1.WriteResult
import okio.ByteString.Companion.toByteString
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * The modem setting store over the root bridge.
 *
 * - Reads use the read-only EFS commands. The bridge checks every path against its read
 *   allow-list before it sends anything to the modem.
 * - Writes and deletes go only through the bridge guarded writer (`WriteRequest`). The writer
 *   checks the IMEI ban, the journal transaction and the signed allow-list, then checks the
 *   expected previous value and reads the value back. A write whose old value the bridge could
 *   not save still applies: the result is [ControlResult.Done] with `oldValueNotSaved` set. This
 *   class adds no other write path, and it never sends "any previous value".
 * - [restoreAll] asks the bridge to put back every open entry of its mutation log. The bridge
 *   always accepts it.
 *
 * [allowList] gives the allow-list of the matched device profile. It is only for the screens:
 * the bridge decides with its own signed copy.
 */
class BridgeNvStore(
    private val commands: BridgeCommands,
    private val allowList: () -> List<NvAllowListEntry>,
    private val writeTimeoutMs: Long = WRITE_TIMEOUT_MS,
) : NvStore {
    override val meta: PluginMeta = PluginMeta(
        id = ID,
        version = 1,
        apiLevels = CORE_API_LEVEL..CORE_API_LEVEL,
        requires = emptySet(),
        provides = setOf(CapabilityId(EFS_READ_CAPABILITY)),
    )

    override fun allowList(): List<NvAllowListEntry> = try {
        allowList.invoke()
    } catch (@Suppress("TooGenericExceptionCaught") e: RuntimeException) {
        emptyList()
    }

    override suspend fun read(path: String): NvReadResult = readResultOf(commands.efsRead(path))

    override suspend fun stat(path: String): NvStat? = when (val outcome = commands.efsStat(path)) {
        is CommandOutcome.Success -> parseStat(path, outcome.payload) ?: throw IOException("bad stat reply")
        is CommandOutcome.Failed -> if (outcome.error == NOT_FOUND) null else throw IOException(outcome.error)
        else -> throw IOException(describe(outcome))
    }

    override suspend fun list(dir: String): List<NvEntry> = when (val outcome = commands.efsList(dir)) {
        is CommandOutcome.Success -> parseListing(dir, outcome.payload) ?: throw IOException("bad listing reply")
        else -> throw IOException(describe(outcome))
    }

    override suspend fun write(
        path: String,
        bytes: ByteArray,
        expectPrev: ExpectPrev,
        txn: TxnId,
    ): ControlResult {
        if (bytes.isEmpty()) return ControlResult.Refused(RefuseReason.NOT_ALLOW_LISTED, "an empty value")
        shapeRefusal(txn, expectPrev)?.let { return it }
        return send(request(path, txn, expectPrev).copy(nightjar_contract_v1_bytes = bytes.toByteString()))
    }

    override suspend fun delete(path: String, expectPrev: ExpectPrev, txn: TxnId): ControlResult {
        shapeRefusal(txn, expectPrev)?.let { return it }
        return send(request(path, txn, expectPrev).copy(unlink = true))
    }

    /**
     * Summaries of the restore reports that the bridge sends on its own right after a session
     * starts: it put back journal entries of an earlier run. Show each one like the result of
     * [restoreAll].
     */
    val startupRestores: Flow<RestoreAllResult> get() = commands.unsolicitedRestoreReports.map { summaryOf(it) }

    /**
     * Asks the bridge to restore every open entry of its mutation log, newest first. Returns the
     * summary, or [RestoreAllResult.NotDone] when the bridge did not answer.
     */
    suspend fun restoreAll(): RestoreAllResult = when (val reply = commands.restoreAll(RESTORE_TIMEOUT_MS)) {
        is BridgeReply.Answered -> summaryOf(reply.value)
        is BridgeReply.NotSent -> RestoreAllResult.NotDone(reply.reason)
        is BridgeReply.Unknown -> RestoreAllResult.NotDone(reply.reason)
    }

    /**
     * Why a request cannot go to the bridge, or null when it can. Nothing is sent for:
     * - no journal transaction (transaction 0);
     * - an expected previous value that is only a digest: the guarded writer needs the exact bytes.
     */
    private fun shapeRefusal(txn: TxnId, expectPrev: ExpectPrev): ControlResult? = when {
        txn.value == 0L -> ControlResult.Refused(RefuseReason.NO_TXN, "the write has no journal transaction")
        expectPrev is ExpectPrev.Sha256 ->
            ControlResult.Refused(RefuseReason.PREV_MISMATCH, "the guarded writer needs the exact previous value")
        else -> null
    }

    /** The request for [path], without the value. [shapeRefusal] must be null. */
    private fun request(path: String, txn: TxnId, expectPrev: ExpectPrev): WriteRequest {
        val base = WriteRequest(
            txn_id = txn.value,
            action_id = ACTION_ID,
            efs_path = path,
        )
        return when (expectPrev) {
            ExpectPrev.Absent -> base.copy(absent = true)
            ExpectPrev.Any -> base.copy(any = true)
            is ExpectPrev.Value -> base.copy(prev_bytes = expectPrev.bytes.toByteString())
            is ExpectPrev.Sha256 -> base
        }
    }

    /**
     * Sends [request]. A reply that never came (time-out, lost connection) throws [IOException]:
     * the write may have happened, so the caller must read the value back ([guardedApply] turns
     * this into an uncertain result).
     */
    private suspend fun send(request: WriteRequest): ControlResult =
        when (val reply = commands.write(request, writeTimeoutMs)) {
            is BridgeReply.Answered -> resultOf(reply.value)
            is BridgeReply.NotSent -> notSent(reply.reason)
            is BridgeReply.Unknown -> throw IOException("no answer to the write: ${reply.reason}")
        }

    companion object {
        /** The plug-in ID of this store. */
        const val ID: String = "bridge_nv_store"

        /** The action name that the bridge mutation log records for these writes. */
        const val ACTION_ID: String = "nv_store"

        /** The bridge error code of a path that does not exist. */
        const val NOT_FOUND: String = "not_found"

        /** The bridge write time limit: the write, the expected-previous read and the read-back. */
        const val WRITE_TIMEOUT_MS: Long = 15_000L

        /** The restore-all time limit: one revert per open entry. */
        const val RESTORE_TIMEOUT_MS: Long = 60_000L

        private const val EFS_READ_CAPABILITY = "obs.efs.read"
        private const val STAT_LEN = 24
        private const val S_IFMT = 0xF000
        private const val S_IFDIR = 0x4000
        private const val LIST_HEADER_LEN = 9
        private const val LIST_ENTRY_FIXED_LEN = 22
        private const val LIST_MAX_ENTRIES = 1_024
        private const val TYPE_DIRECTORY = 1

        /** The result of a read command: a missing file is [NvReadResult.Absent]. */
        fun readResultOf(outcome: CommandOutcome): NvReadResult = when (outcome) {
            is CommandOutcome.Success -> NvReadResult.Present(outcome.payload)
            is CommandOutcome.Failed ->
                if (outcome.error == NOT_FOUND) NvReadResult.Absent else NvReadResult.Error(outcome.error)
            else -> NvReadResult.Error(describe(outcome))
        }

        /** The control result of one answer of the guarded writer. */
        fun resultOf(result: WriteResult): ControlResult = when (result.status) {
            WriteResult.Status.STATUS_WRITTEN ->
                ControlResult.Done(
                    if (result.readback_absent) null else result.readback.toByteArray(),
                    oldValueNotSaved = result.old_value_not_saved,
                )
            WriteResult.Status.STATUS_REFUSED_ALLOWLIST ->
                ControlResult.Refused(RefuseReason.NOT_ALLOW_LISTED, "refused_allowlist")
            WriteResult.Status.STATUS_REFUSED_NEVER_TOUCH ->
                ControlResult.Refused(RefuseReason.NEVER_TOUCH, "refused_never_touch")
            WriteResult.Status.STATUS_REFUSED_PREV_MISMATCH ->
                ControlResult.Refused(RefuseReason.PREV_MISMATCH, "refused_prev_mismatch")
            WriteResult.Status.STATUS_REFUSED_NO_TXN -> ControlResult.Refused(RefuseReason.NO_TXN, "refused_no_txn")
            WriteResult.Status.STATUS_IO_ERROR -> ControlResult.Failed("io_error")
            WriteResult.Status.STATUS_UNSPECIFIED -> ControlResult.Failed("unknown_status")
        }

        /** A write that the client did not send. Nothing reached the modem. */
        fun notSent(reason: String): ControlResult = when (reason) {
            BridgeReplyReasons.NO_TXN -> ControlResult.Refused(RefuseReason.NO_TXN, reason)
            BridgeReplyReasons.UNKNOWN_KIND -> ControlResult.Unsupported
            else -> ControlResult.Refused(RefuseReason.NOT_AVAILABLE, reason)
        }

        /** The summary of a restore-all report. */
        fun summaryOf(report: RestoreReport): RestoreAllResult {
            val failed = report.items.count { it.status != WriteResult.Status.STATUS_WRITTEN }
            return RestoreAllResult.Done(restored = report.items.size - failed, failed = failed)
        }

        /**
         * Parses the stat reply of [path]: six little-endian 32-bit values (mode, size, links,
         * access time, data change time, attribute change time). Null when it is too short.
         */
        fun parseStat(path: String, bytes: ByteArray): NvStat? {
            if (bytes.size < STAT_LEN) return null
            val buffer = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
            val mode = buffer.int
            val size = buffer.int.toLong() and 0xFFFF_FFFFL
            return NvStat(path = path, sizeBytes = size, isDirectory = (mode and S_IFMT) == S_IFDIR, mode = mode)
        }

        /**
         * Parses the listing reply of [dir]. Null when the bytes do not match the format. A name
         * that is empty, holds a slash or a control character is skipped.
         */
        fun parseListing(dir: String, bytes: ByteArray): List<NvEntry>? {
            if (bytes.size < LIST_HEADER_LEN) return null
            val buffer = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
            val count = buffer.int.toLong() and 0xFFFF_FFFFL
            buffer.int // skipped names
            buffer.get() // stopped early
            if (count > LIST_MAX_ENTRIES) return null
            val out = ArrayList<NvEntry>(count.toInt())
            repeat(count.toInt()) {
                if (buffer.remaining() < LIST_ENTRY_FIXED_LEN) return null
                val type = buffer.get().toInt() and 0xFF
                repeat(5) { buffer.int } // mode, size, access, data change, attribute change
                val nameLen = buffer.get().toInt() and 0xFF
                if (buffer.remaining() < nameLen) return null
                val nameBytes = ByteArray(nameLen)
                buffer.get(nameBytes)
                val name = String(nameBytes, Charsets.UTF_8)
                if (name.isEmpty() || name.contains('/') || name.any { it.isISOControl() }) return@repeat
                val path = if (dir.endsWith('/')) dir + name else "$dir/$name"
                out += NvEntry(name = name, path = path, isDirectory = type == TYPE_DIRECTORY)
            }
            return out
        }

        private fun describe(outcome: CommandOutcome): String = when (outcome) {
            is CommandOutcome.Success -> "ok"
            is CommandOutcome.Failed -> outcome.error
            is CommandOutcome.Refused -> "refused:${outcome.detail}"
            CommandOutcome.Timeout -> "timeout"
            CommandOutcome.Unsupported -> "unsupported"
        }
    }
}

/** The result of a bridge restore-all. */
sealed interface RestoreAllResult {
    /** The bridge answered: [restored] entries are back, [failed] entries are not. */
    data class Done(val restored: Int, val failed: Int) : RestoreAllResult

    /** The bridge did not answer. [reason] is a short key. */
    data class NotDone(val reason: String) : RestoreAllResult
}
