package dev.nightjar.mast.detection.analyzers.invalid_identity

import dev.nightjar.mast.dal.api.model.Plmn
import nightjar.contract.v1.CellKey
import nightjar.contract.v1.NetType

/**
 * Why a cell identity is not one that real networks use. [key] is the descriptor reason key. The
 * order is the check order: a cell gets the first reason that applies.
 */
internal enum class InvalidReason(val key: String) {
    /** The test network code 001 on a SIM that is not a test SIM. */
    TEST_PLMN("test_plmn"),

    /** A country code that ITU-T E.212 does not assign, or that is not three digits. */
    UNKNOWN_MCC("unknown_mcc"),

    /** A reserved tracking area code (LTE: 0, FFFE, FFFF; NR: 0, FFFFFE, FFFFFF). */
    RESERVED_TAC("reserved_tac"),

    /** A reserved location area code (GSM, UMTS: 0, FFFE). */
    RESERVED_LAC("reserved_lac"),

    /** A cell ID of 0. */
    ZERO_CELL_ID("zero_cell_id"),

    /** A cell ID above the range of its network type. */
    CELL_ID_OUT_OF_RANGE("cell_id_out_of_range"),
}

/**
 * Checks the global identity of a serving cell.
 *
 * - A cell without a global identity (MCC empty) is not checked. The contract writes a cell whose
 *   framework values were unavailable (`CellInfo.UNAVAILABLE`) that way, and unavailable is
 *   unknown, not invalid.
 * - The test code 001 is a reason only when the SIM home network is known and is not a test
 *   network. With an unknown home network the check stays silent: unknown never raises.
 * - The MNC is not checked.
 * - Area code and cell ID are checked for GSM, UMTS, LTE and NR only. Other network types
 *   (satellite, Wi-Fi calling, none) have no such ranges here.
 */
internal object CellIdentityCheck {
    private val LTE_RESERVED_TACS: Set<Long> = setOf(0L, 0xFFFEL, 0xFFFFL)
    private val NR_RESERVED_TACS: Set<Long> = setOf(0L, 0xFF_FFFEL, 0xFF_FFFFL)
    private val RESERVED_LACS: Set<Long> = setOf(0L, 0xFFFEL)
    private const val UINT32_MASK: Long = 0xFFFF_FFFFL

    /** The largest cell ID: 16 bits (GSM), 28 bits (UMTS, LTE), 36 bits (NR). */
    private const val GSM_MAX_CELL_ID: Long = 0xFFFFL
    private const val CELL_ID_28_BIT_MAX: Long = 0xFFF_FFFFL
    private const val CELL_ID_36_BIT_MAX: Long = 0xF_FFFF_FFFFL

    /** Returns the first reason why [cell] is invalid, or null when it is valid or not checkable. */
    fun reasonOf(cell: CellKey, homePlmn: Plmn?): InvalidReason? {
        val mcc = cell.mcc
        if (mcc.isEmpty()) return null
        if (mcc.length != 3 || !mcc.all { it in '0'..'9' }) return InvalidReason.UNKNOWN_MCC
        if (mcc == TEST_MCC) {
            val home = homePlmn ?: return null
            if (home.mcc != TEST_MCC) return InvalidReason.TEST_PLMN
        } else if (mcc !in E212_COUNTRY_CODES) {
            return InvalidReason.UNKNOWN_MCC
        }
        return areaReason(cell) ?: cellIdReason(cell)
    }

    private fun areaReason(cell: CellKey): InvalidReason? {
        // tac_or_lac is an unsigned 32-bit value in a signed Kotlin Int.
        val area = cell.tac_or_lac.toLong() and UINT32_MASK
        return when (cell.net_type) {
            NetType.NET_TYPE_LTE -> InvalidReason.RESERVED_TAC.takeIf { area in LTE_RESERVED_TACS }
            NetType.NET_TYPE_NR_SA, NetType.NET_TYPE_NR_NSA ->
                InvalidReason.RESERVED_TAC.takeIf { area in NR_RESERVED_TACS }
            NetType.NET_TYPE_GSM, NetType.NET_TYPE_UMTS -> InvalidReason.RESERVED_LAC.takeIf { area in RESERVED_LACS }
            else -> null
        }
    }

    private fun cellIdReason(cell: CellKey): InvalidReason? {
        val max = when (cell.net_type) {
            NetType.NET_TYPE_GSM -> GSM_MAX_CELL_ID
            NetType.NET_TYPE_UMTS, NetType.NET_TYPE_LTE -> CELL_ID_28_BIT_MAX
            NetType.NET_TYPE_NR_SA, NetType.NET_TYPE_NR_NSA -> CELL_ID_36_BIT_MAX
            else -> return null
        }
        // cell_id is an unsigned 64-bit value in a signed Kotlin Long: a negative value is above
        // every range.
        val id = cell.cell_id
        return when {
            id == 0L -> InvalidReason.ZERO_CELL_ID
            id < 0L || id > max -> InvalidReason.CELL_ID_OUT_OF_RANGE
            else -> null
        }
    }
}
