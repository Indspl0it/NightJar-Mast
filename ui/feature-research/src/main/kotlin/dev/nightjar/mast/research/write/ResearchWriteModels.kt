package dev.nightjar.mast.research.write

import dev.nightjar.mast.dal.api.plugin.TxnId
import java.util.Locale

/** What a research write changes. */
enum class WriteKind(val auditAction: String) {
    /** One NV item or file in the modem file system. */
    NV_ITEM("nv_write"),

    /** One QMI message to the modem. The target is a [QmiTarget] text, the value is the TLV bytes. */
    QMI_MESSAGE("qmi_write"),
}

/** The target text of a QMI research write: `qmi:<service number>/0x<message ID>`. */
object QmiTarget {
    private const val PREFIX = "qmi:"
    private const val MAX_SERVICE = 0xFF
    private const val MAX_MESSAGE = 0xFFFF

    fun format(service: Int, messageId: Int): String {
        require(service in 0..MAX_SERVICE && messageId in 0..MAX_MESSAGE) { "A QMI target needs a service and a message ID." }
        return String.format(Locale.ROOT, "%s%d/0x%04X", PREFIX, service, messageId)
    }

    /** The service number and message ID of [target], or null when it is not a QMI target. */
    fun parse(target: String): Pair<Int, Int>? {
        if (!target.startsWith(PREFIX)) return null
        val parts = target.removePrefix(PREFIX).split('/')
        if (parts.size != 2 || !parts[1].startsWith("0x")) return null
        val service = parts[0].toIntOrNull() ?: return null
        val message = parts[1].removePrefix("0x").toIntOrNull(radix = 16) ?: return null
        return if (service in 0..MAX_SERVICE && message in 0..MAX_MESSAGE) service to message else null
    }
}

/**
 * One research write.
 *
 * @property target the NV path. Printable, not blank, at most [MAX_TARGET] characters.
 * @property previous the value that the screen showed, or null when it was not known. The
 *   journal record keeps it. The writer accepts any value that the target holds at write time.
 * @property next the new value. At most [MAX_VALUE_BYTES] bytes.
 */
class ResearchWriteRequest(
    val kind: WriteKind,
    val target: String,
    previous: ByteArray?,
    next: ByteArray,
) {
    private val previousBytes: ByteArray? = previous?.copyOf()
    private val nextBytes: ByteArray = next.copyOf()

    init {
        require(target.isNotBlank() && target.length <= MAX_TARGET && target.none { it.isISOControl() }) {
            "A research write needs a printable target of at most $MAX_TARGET characters"
        }
        require(nextBytes.size <= MAX_VALUE_BYTES) { "A research write value has at most $MAX_VALUE_BYTES bytes" }
        require(previousBytes == null || previousBytes.size <= MAX_VALUE_BYTES) {
            "A research write value has at most $MAX_VALUE_BYTES bytes"
        }
    }

    /** The journal trigger of every research write. */
    val trigger: String get() = TRIGGER

    /** A copy of the previous value, or null when it was not known. */
    fun previous(): ByteArray? = previousBytes?.copyOf()

    /** A copy of the new value. */
    fun next(): ByteArray = nextBytes.copyOf()

    override fun equals(other: Any?): Boolean = other is ResearchWriteRequest &&
        other.kind == kind &&
        other.target == target &&
        other.previousBytes.contentEquals(previousBytes) &&
        other.nextBytes.contentEquals(nextBytes)

    override fun hashCode(): Int =
        ((kind.hashCode() * 31 + target.hashCode()) * 31 + previousBytes.contentHashCode()) * 31 + nextBytes.contentHashCode()

    override fun toString(): String = "ResearchWriteRequest(kind=$kind, target=$target, next=${nextBytes.size} bytes)"

    companion object {
        /** The journal trigger of every research write. */
        const val TRIGGER: String = "research"

        /** A research write of one QMI message: [tlvs] are the encoded request TLVs. */
        fun qmi(service: Int, messageId: Int, tlvs: ByteArray): ResearchWriteRequest =
            ResearchWriteRequest(WriteKind.QMI_MESSAGE, QmiTarget.format(service, messageId), previous = null, next = tlvs)

        /** The longest target. */
        const val MAX_TARGET: Int = 512

        /** The largest value. */
        const val MAX_VALUE_BYTES: Int = 4_096
    }
}

/** Why the bridge or the runtime refused a research write. */
enum class RefusalReason(val code: String) {
    /** The one hard ban of the bridge: the IMEI NV item. There is no override. */
    HARD_BAN("hard_ban"),

    /** The write gate is closed: research mode is off. */
    LOCKED("locked"),

    /** Another refusal of the runtime or the bridge. The detail says which. */
    OTHER("other"),
}

/** The result of one research write. */
sealed interface ResearchWriteOutcome {
    /** The journal transaction, or null when no transaction started. */
    val txn: TxnId?

    /** No write path is bound in this build. Nothing was sent. */
    data object NotAvailable : ResearchWriteOutcome {
        override val txn: TxnId? = null
    }

    /** The write was refused and nothing changed. */
    data class Refused(val reason: RefusalReason, val detail: String, override val txn: TxnId? = null) : ResearchWriteOutcome

    /**
     * The write is done and the read-back matches. When [oldValueNotSaved] is true, the bridge could
     * not read the old value, so there is nothing to put back. [response] is the whole read-back
     * as hex. [readBack] is the same text cut for display. A QMI write has the response TLVs here.
     */
    data class Applied(
        override val txn: TxnId,
        val readBack: String?,
        val oldValueNotSaved: Boolean = false,
        val response: String? = null,
    ) : ResearchWriteOutcome

    /**
     * The write failed, for example because the read-back did not match the new value. Nothing is
     * written back. [response] is the answer of the modem as hex, when it sent one (a QMI error).
     */
    data class Failed(override val txn: TxnId?, val error: String, val response: String? = null) : ResearchWriteOutcome

    /**
     * The result is not known yet, for example after the app stopped during the write. The journal
     * settles the transaction at the next start.
     */
    data class Pending(override val txn: TxnId, val detail: String) : ResearchWriteOutcome
}

/** One research write in the journal, for the list of recent writes. */
data class ResearchWriteRecord(
    val txn: TxnId,
    val kind: WriteKind,
    val target: String,
    val startedMs: Long,
    val outcome: ResearchWriteOutcome,
)

/** One row for the `research_audit` table. */
data class ResearchWriteAuditEntry(
    val tsMs: Long,
    val tool: String,
    val action: String,
    val target: String,
    val journalTxn: String?,
    val result: String,
) {
    /** Every research write is a write. */
    val isWrite: Boolean get() = true
}

/** The audit text of an outcome and the bounds of the text that the result shows. */
object ResearchWriteText {
    /** The audit tool name of the research write step. */
    const val AUDIT_TOOL: String = "research_write"

    /** The audit result of the row that every attempt writes before it is sent. */
    const val RESULT_SUBMITTED: String = "submitted"

    /** The longest detail text that the result shows and the audit stores. */
    const val MAX_DETAIL: Int = 200

    /** The audit result of [outcome]. */
    fun auditResult(outcome: ResearchWriteOutcome): String = when (outcome) {
        ResearchWriteOutcome.NotAvailable -> "not_available"
        is ResearchWriteOutcome.Refused -> "refused:${outcome.reason.code}"
        is ResearchWriteOutcome.Applied -> if (outcome.oldValueNotSaved) "applied:old_value_not_saved" else "applied"
        is ResearchWriteOutcome.Failed -> "failed"
        is ResearchWriteOutcome.Pending -> "pending"
    }

    /** [text] with control characters replaced and cut to [MAX_DETAIL] characters. */
    fun clean(text: String?): String {
        val printable = text.orEmpty().map { if (it.isISOControl()) ' ' else it }.joinToString("").trim()
        return if (printable.length <= MAX_DETAIL) printable else printable.take(MAX_DETAIL - 1) + "…"
    }
}
