package dev.nightjar.mast.core.api.model

import nightjar.contract.v1.CellKey
import nightjar.contract.v1.NetType

/**
 * The canonical text form of a cell key, and its conversion to and from the contract [CellKey].
 *
 * There are two forms:
 * - A cell with a decoded global ID: `<net>:<mcc>-<mnc>:<tac>:<cid>`, for example
 *   `lte:001-01:1:256`. The MCC has exactly 3 digits. The MNC keeps its own 2 or 3 digits, so
 *   `01` and `001` are different networks. `tac` is the tracking or location area code. `cid` is
 *   the CI, ECI or NCI.
 * - A cell without a global ID: `<net>:local:<arfcn>:<pci>`.
 *
 * `net` is one of [NET_TYPES]. All numbers are ASCII decimal digits, with no sign and no spaces.
 * `tac`, `cid`, `arfcn` and `pci` have no leading zero ("0" itself is allowed), so each cell has
 * exactly one key. The MCC and MNC keep their leading zeros.
 *
 * The text form does not keep the 5G mode. Both 5G network types give `nr`, and [toProto] gives
 * [NetType.NET_TYPE_NR_SA] for `nr`.
 *
 * @since apiLevel 1
 */
public object CellKeys {
    /**
     * The network type keys allowed in a cell key.
     *
     * @since apiLevel 1
     */
    public val NET_TYPES: Set<String> = setOf("gsm", "umts", "lte", "nr", "ntn_iot", "ntn_nr")

    private const val LOCAL: String = "local"
    private const val UINT32_MAX: Long = 0xFFFF_FFFFL

    private val NET_GROUP: String = NET_TYPES.joinToString("|")
    private val MCC_PATTERN: Regex = Regex("[0-9]{3}")
    private val MNC_PATTERN: Regex = Regex("[0-9]{2,3}")
    // A number has no leading zero, so each cell has exactly one key. "0" itself is allowed.
    private const val NUMBER: String = "(0|[1-9][0-9]*)"
    private val GLOBAL_PATTERN: Regex = Regex("($NET_GROUP):([0-9]{3})-([0-9]{2,3}):$NUMBER:$NUMBER")
    private val LOCAL_PATTERN: Regex = Regex("($NET_GROUP):$LOCAL:$NUMBER:$NUMBER")

    /**
     * Returns the key of a cell with a decoded global ID.
     *
     * @throws IllegalArgumentException when [netType] is not in [NET_TYPES], [mcc] is not exactly 3
     *   ASCII digits, [mnc] is not 2 or 3 ASCII digits, or [tacOrLac] or [cid] is negative.
     * @since apiLevel 1
     */
    public fun global(netType: String, mcc: String, mnc: String, tacOrLac: Long, cid: Long): String {
        requireNetType(netType)
        require(MCC_PATTERN.matches(mcc)) { "The MCC must be exactly 3 digits." }
        require(MNC_PATTERN.matches(mnc)) { "The MNC must be 2 or 3 digits." }
        require(tacOrLac >= 0 && cid >= 0) { "Cell key numbers cannot be negative." }
        return "$netType:$mcc-$mnc:$tacOrLac:$cid"
    }

    /**
     * Returns the key of a cell without a decoded global ID.
     *
     * @throws IllegalArgumentException when [netType] is not in [NET_TYPES], or [arfcn] or [pci]
     *   is negative.
     * @since apiLevel 1
     */
    public fun local(netType: String, arfcn: Int, pci: Int): String {
        requireNetType(netType)
        require(arfcn >= 0 && pci >= 0) { "Cell key numbers cannot be negative." }
        return "$netType:$LOCAL:$arfcn:$pci"
    }

    /**
     * Returns true when [key] has one of the two canonical forms.
     *
     * @since apiLevel 1
     */
    public fun isValid(key: String): Boolean = GLOBAL_PATTERN.matches(key) || LOCAL_PATTERN.matches(key)

    /**
     * Returns the network type key of a valid [key], or null when [key] is not valid.
     *
     * @since apiLevel 1
     */
    public fun netTypeOf(key: String): String? = if (isValid(key)) key.substringBefore(':') else null

    /**
     * Returns the cell key network type for a contract [NetType], or null when the type has no
     * cells (Wi-Fi calling, no service, not known).
     *
     * Both 5G types map to `nr`.
     *
     * @since apiLevel 1
     */
    public fun netTypeKey(netType: NetType): String? = when (netType) {
        NetType.NET_TYPE_GSM -> "gsm"
        NetType.NET_TYPE_UMTS -> "umts"
        NetType.NET_TYPE_LTE -> "lte"
        NetType.NET_TYPE_NR_NSA -> "nr"
        NetType.NET_TYPE_NR_SA -> "nr"
        NetType.NET_TYPE_NTN_NB_IOT -> "ntn_iot"
        NetType.NET_TYPE_NTN_NR -> "ntn_nr"
        NetType.NET_TYPE_IWLAN -> null
        NetType.NET_TYPE_NONE -> null
        NetType.NET_TYPE_UNSPECIFIED -> null
    }

    /**
     * Returns the canonical key of a contract [cell], or null when the cell has no key.
     *
     * The result is the global form when the cell has a valid MCC and MNC. It is the local form
     * when the cell has no MCC and no MNC but has a channel number and a physical cell identity.
     * Otherwise the result is null, for example for an unknown network type, a malformed MCC or a
     * cell ID that does not fit a signed 64-bit value.
     *
     * @since apiLevel 1
     */
    public fun fromProto(cell: CellKey): String? {
        val net = netTypeKey(cell.net_type) ?: return null
        val hasPlmn = cell.mcc.isNotEmpty() || cell.mnc.isNotEmpty()
        if (hasPlmn) {
            if (!MCC_PATTERN.matches(cell.mcc) || !MNC_PATTERN.matches(cell.mnc)) return null
            if (cell.cell_id < 0) return null
            // tac_or_lac is an unsigned 32-bit field that Kotlin holds in a signed Int.
            val tac = cell.tac_or_lac.toLong() and UINT32_MAX
            return global(net, cell.mcc, cell.mnc, tac, cell.cell_id)
        }
        val arfcn = cell.arfcn ?: return null
        val pci = cell.pci ?: return null
        if (arfcn < 0 || pci < 0) return null
        return local(net, arfcn, pci)
    }

    /**
     * Returns the contract [CellKey] for a canonical [key], or null when [key] is not valid or a
     * number does not fit its contract field.
     *
     * The key `nr` gives [NetType.NET_TYPE_NR_SA], because the text form does not keep the 5G
     * mode. The satellite keys set `ntn` to true.
     *
     * @since apiLevel 1
     */
    public fun toProto(key: String): CellKey? {
        GLOBAL_PATTERN.matchEntire(key)?.let { match ->
            val values = match.groupValues
            val net = netTypeFor(values.getOrNull(1) ?: return null) ?: return null
            val tac = values.getOrNull(4)?.toLongOrNull() ?: return null
            val cid = values.getOrNull(5)?.toLongOrNull() ?: return null
            if (tac > UINT32_MAX) return null
            return CellKey(
                net_type = net,
                mcc = values.getOrNull(2) ?: return null,
                mnc = values.getOrNull(3) ?: return null,
                tac_or_lac = tac.toInt(),
                cell_id = cid,
                ntn = net.isNtn(),
            )
        }
        LOCAL_PATTERN.matchEntire(key)?.let { match ->
            val values = match.groupValues
            val net = netTypeFor(values.getOrNull(1) ?: return null) ?: return null
            val arfcn = values.getOrNull(2)?.toIntOrNull() ?: return null
            val pci = values.getOrNull(3)?.toIntOrNull() ?: return null
            return CellKey(net_type = net, arfcn = arfcn, pci = pci, ntn = net.isNtn())
        }
        return null
    }

    private fun netTypeFor(key: String): NetType? = when (key) {
        "gsm" -> NetType.NET_TYPE_GSM
        "umts" -> NetType.NET_TYPE_UMTS
        "lte" -> NetType.NET_TYPE_LTE
        "nr" -> NetType.NET_TYPE_NR_SA
        "ntn_iot" -> NetType.NET_TYPE_NTN_NB_IOT
        "ntn_nr" -> NetType.NET_TYPE_NTN_NR
        else -> null
    }

    private fun NetType.isNtn(): Boolean =
        this == NetType.NET_TYPE_NTN_NB_IOT || this == NetType.NET_TYPE_NTN_NR

    private fun requireNetType(netType: String) {
        require(netType in NET_TYPES) { "Unknown network type key: $netType" }
    }
}
