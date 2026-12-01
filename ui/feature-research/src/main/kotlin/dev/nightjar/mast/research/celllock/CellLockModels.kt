package dev.nightjar.mast.research.celllock

/**
 * The network type of a cell lock. The OEM radio service takes a lock for LTE and for NR only.
 *
 * @property maxPci The largest physical cell ID of the type (3GPP TS 36.211 and TS 38.211).
 * @property maxArfcn The largest channel number of the type: EARFCN (TS 36.101) or NR-ARFCN (TS 38.104).
 */
enum class LockNetType(val maxPci: Int, val maxArfcn: Int) {
    LTE(maxPci = 503, maxArfcn = 262_143),
    NR(maxPci = 1_007, maxArfcn = 3_279_165),
}

/** What a lock control sends to the modem. The audit table stores [auditAction]. */
enum class CellLockAction(val auditAction: String) {
    /** Lock a SIM to one cell and band. */
    LOCK("lock_cell"),

    /** Remove the cell and band lock of a network type. */
    UNLOCK("unlock_cell"),
}

/**
 * One request to lock a SIM to a cell and band.
 *
 * [scs], [band] and [lockMode] go to the modem as typed. A value of 0 means "not set" for the
 * fields that a lock does not need. Their exact meaning is not verified on a phone.
 *
 * @property sim The SIM slot index: 0 for SIM 1, 1 for SIM 2.
 * @property netType The network type of the cell.
 * @property arfcn The channel number of the cell, in `0..netType.maxArfcn`.
 * @property pci The physical cell ID, in `0..netType.maxPci`.
 * @property band The band number, 0 or more.
 * @property scs The NR subcarrier spacing code, 0 for LTE.
 * @property lockMode The lock mode code of the OEM, 0 or more.
 * @property enforce The vendor enforce flag.
 * @property enableGsm1900 True to enable the GSM 1900 band in the lock.
 */
data class CellLockRequest(
    val sim: Int,
    val netType: LockNetType,
    val arfcn: Int,
    val pci: Int,
    val band: Int = 0,
    val scs: Int = 0,
    val lockMode: Int = 0,
    val enforce: Boolean = false,
    val enableGsm1900: Boolean = false,
) {
    init {
        require(sim in SIM_SLOTS) { "SIM slot index out of range: $sim" }
        require(arfcn in 0..netType.maxArfcn) { "Channel number out of range: $arfcn" }
        require(pci in 0..netType.maxPci) { "Physical cell ID out of range: $pci" }
        require(band >= 0 && scs >= 0 && lockMode >= 0) { "band, scs and lock mode are 0 or more" }
    }

    /** The audit target: SIM, network type, channel number and physical cell ID. No location, no identity. */
    val target: String get() = "sim${sim + 1}/${netType.name.lowercase()}/arfcn$arfcn/pci$pci"

    companion object {
        /** The SIM slot indexes that the OEM radio service has. */
        val SIM_SLOTS: IntRange = 0..1
    }
}

/** The audit target of a lock removal. */
fun unlockTarget(sim: Int, netType: LockNetType): String = "sim${sim + 1}/${netType.name.lowercase()}"

/** The fields of the lock form that hold a number. */
enum class LockField { ARFCN, PCI, BAND, SCS, LOCK_MODE }

/**
 * The text that the user typed, field by field. The form keeps text so that a half typed number
 * stays on screen. [CellLockInput.parse] turns it into a [CellLockRequest].
 */
data class CellLockForm(
    val sim: Int = 0,
    val netType: LockNetType = LockNetType.LTE,
    val arfcn: String = "",
    val pci: String = "",
    val band: String = DEFAULT_NUMBER,
    val scs: String = DEFAULT_NUMBER,
    val lockMode: String = DEFAULT_NUMBER,
    val enforce: Boolean = false,
    val enableGsm1900: Boolean = false,
) {
    companion object {
        const val DEFAULT_NUMBER: String = "0"
    }
}

/** The result of reading the form. */
sealed interface CellLockParse {
    /** Every field is valid. */
    data class Valid(val request: CellLockRequest) : CellLockParse

    /**
     * At least one field is not valid. [empty] holds the required fields that are still empty: the
     * screen does not mark them as an error before the user types.
     */
    data class Invalid(val bad: Set<LockField>, val empty: Set<LockField>) : CellLockParse
}

/** Reads the lock form. The primitives of the OEM module check every range again before they send. */
object CellLockInput {
    /** The longest number that a field takes. A longer number is not valid. */
    const val MAX_DIGITS: Int = 10

    /** The largest band number the form accepts. The modem decides what it supports. */
    const val MAX_BAND: Int = 1_023

    /** The largest SCS code and lock mode code the form accepts. Both are one byte in the OEM service. */
    const val MAX_CODE: Int = 255

    fun parse(form: CellLockForm): CellLockParse {
        val bad = linkedSetOf<LockField>()
        val empty = linkedSetOf<LockField>()
        val arfcn = number(form.arfcn, form.netType.maxArfcn, LockField.ARFCN, bad, empty, required = true)
        val pci = number(form.pci, form.netType.maxPci, LockField.PCI, bad, empty, required = true)
        val band = number(form.band, MAX_BAND, LockField.BAND, bad, empty, required = false)
        val scs = number(form.scs, MAX_CODE, LockField.SCS, bad, empty, required = false)
        val lockMode = number(form.lockMode, MAX_CODE, LockField.LOCK_MODE, bad, empty, required = false)
        if (bad.isNotEmpty() || empty.isNotEmpty() ||
            arfcn == null || pci == null || band == null || scs == null || lockMode == null
        ) {
            return CellLockParse.Invalid(bad, empty)
        }
        return CellLockParse.Valid(
            CellLockRequest(
                sim = form.sim,
                netType = form.netType,
                arfcn = arfcn,
                pci = pci,
                band = band,
                scs = scs,
                lockMode = lockMode,
                enforce = form.enforce,
                enableGsm1900 = form.enableGsm1900,
            ),
        )
    }

    /** [text] without anything but decimal digits, at most [MAX_DIGITS] of them. */
    fun digitsOnly(text: String): String = text.filter { it in '0'..'9' }.take(MAX_DIGITS)

    private fun number(
        text: String,
        max: Int,
        field: LockField,
        bad: MutableSet<LockField>,
        empty: MutableSet<LockField>,
        required: Boolean,
    ): Int? {
        val trimmed = text.trim()
        if (trimmed.isEmpty()) {
            // A required field that is empty is not an error yet. An optional field that is empty
            // is not valid, because the modem would get no value.
            if (required) empty += field else bad += field
            return null
        }
        val value = if (trimmed.length <= MAX_DIGITS && trimmed.all { it in '0'..'9' }) trimmed.toLongOrNull() else null
        if (value == null || value > max) {
            bad += field
            return null
        }
        return value.toInt()
    }
}
