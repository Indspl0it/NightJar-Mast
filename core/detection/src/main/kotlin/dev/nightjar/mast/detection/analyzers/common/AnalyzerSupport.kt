package dev.nightjar.mast.detection.analyzers.common

import dev.nightjar.mast.core.api.model.CellKeys
import nightjar.contract.v1.CellKey
import nightjar.contract.v1.Confidence
import nightjar.contract.v1.NetType

/**
 * Small pure helpers that the Kotlin analyzers share. None of them throws on any input.
 */
object AnalyzerSupport {
    /** The rank of [confidence]: HIGH 3, MEDIUM 2, LOW 1, anything else 0. */
    fun rank(confidence: Confidence): Int = when (confidence) {
        Confidence.CONFIDENCE_HIGH -> RANK_HIGH
        Confidence.CONFIDENCE_MEDIUM -> RANK_MEDIUM
        Confidence.CONFIDENCE_LOW -> RANK_LOW
        else -> 0
    }

    /** `a - b`, clamped to the Long range instead of wrapping. */
    fun saturatingSub(a: Long, b: Long): Long {
        val r = a - b
        return if (((a xor b) and (a xor r)) < 0) (if (a < 0) Long.MIN_VALUE else Long.MAX_VALUE) else r
    }

    /** `a + b`, clamped to the Long range instead of wrapping. */
    fun saturatingAdd(a: Long, b: Long): Long {
        val r = a + b
        return if (((a xor r) and (b xor r)) < 0) (if (a < 0) Long.MIN_VALUE else Long.MAX_VALUE) else r
    }

    /** The cluster key of [cell], or null when [cell] is null or has no valid key. */
    fun clusterKeyOf(cell: CellKey?): String? = try {
        cell?.let { CellKeys.fromProto(it) }
    } catch (_: IllegalArgumentException) {
        null
    }

    /**
     * True when [cell] has a cell ID in the range of its network type: not 0, not negative and
     * not a framework sentinel such as `Long.MAX_VALUE`. A 5G non-standalone record without an
     * NCI is not valid.
     */
    fun hasValidCellId(cell: CellKey): Boolean {
        val max = when (cell.net_type) {
            NetType.NET_TYPE_LTE -> MAX_ECI
            NetType.NET_TYPE_NR_SA, NetType.NET_TYPE_NR_NSA -> MAX_NCI
            NetType.NET_TYPE_GSM, NetType.NET_TYPE_UMTS -> MAX_LEGACY_CELL_ID
            else -> return false
        }
        return cell.cell_id in 1L..max
    }

    /** True when [mcc] has 3 digits and [mnc] has 2 or 3 digits. */
    fun hasValidPlmn(mcc: String, mnc: String): Boolean = isDigits(mcc, 3..3) && isDigits(mnc, 2..3)

    private fun isDigits(value: String, lengths: IntRange): Boolean = value.length in lengths && value.all { it in '0'..'9' }

    /**
     * [open] with [txn] as the newest open enforcement transaction. When the list holds more than
     * [max], the oldest go, so the newest own change is never the one forgotten. [max] below 1
     * keeps one.
     */
    fun addOpenTxn(open: List<Long>, txn: Long, max: Int): List<Long> = (open - txn + txn).takeLast(max.coerceAtLeast(1))

    /**
     * True while an open enforcement transaction still counts as an own change in progress at [at]:
     * [open] is not empty and the last enforcement event, at [lastEventNs], is at most
     * [OPEN_TXN_MAX_AGE_NS] before [at]. A transaction whose end was lost (a dropped event, a
     * journal crash) then stops hiding real changes after that time. [none] is the "never" value
     * of [lastEventNs].
     */
    fun openTxnActive(open: List<Long>, lastEventNs: Long, none: Long, at: Long): Boolean =
        open.isNotEmpty() && lastEventNs != none && saturatingSub(at, lastEventNs) <= OPEN_TXN_MAX_AGE_NS

    /**
     * The longest time an enforcement transaction stays open with no new event: 5 minutes. A real
     * transaction ends (commit, revert, abort or fail) within seconds; the journal's own timeouts
     * are at most one minute.
     */
    const val OPEN_TXN_MAX_AGE_NS: Long = 5L * 60L * 1_000_000_000L

    const val RANK_HIGH: Int = 3
    const val RANK_MEDIUM: Int = 2
    const val RANK_LOW: Int = 1

    /** The largest LTE E-UTRAN cell ID (28 bits). */
    const val MAX_ECI: Long = (1L shl 28) - 1

    /** The largest NR cell ID (36 bits). */
    const val MAX_NCI: Long = (1L shl 36) - 1

    /** The largest GSM or UMTS cell ID kept (28 bits, the UMTS long cell ID). */
    const val MAX_LEGACY_CELL_ID: Long = (1L shl 28) - 1
}
