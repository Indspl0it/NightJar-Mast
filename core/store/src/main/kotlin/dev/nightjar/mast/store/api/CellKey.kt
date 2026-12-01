package dev.nightjar.mast.store.api

import dev.nightjar.mast.core.api.model.CellKeys
import nightjar.contract.v1.CellKey as ProtoCellKey

/**
 * The cell key format of the store, also used by the tower route.
 *
 * This object only forwards to [CellKeys] in the core API, which owns the format, the checks and the
 * contract mapping. The rules are the same here: `lte:001-01:1:256` for a cell with a global id, and
 * `lte:local:1850:3` for a cell without one.
 */
object CellKey {
    /** Network type keys allowed in a cell key. */
    val NET_TYPES: Set<String> get() = CellKeys.NET_TYPES

    /** The key of a cell with a decoded global id. See [CellKeys.global]. */
    fun global(netType: String, mcc: String, mnc: String, tacOrLac: Long, cid: Long): String =
        CellKeys.global(netType, mcc, mnc, tacOrLac, cid)

    /** The key of a cell without a decoded global id. See [CellKeys.local]. */
    fun local(netType: String, arfcn: Int, pci: Int): String = CellKeys.local(netType, arfcn, pci)

    /** True when [key] has one of the two canonical forms. */
    fun isValid(key: String): Boolean = CellKeys.isValid(key)

    /** The network type of a valid key, otherwise null. */
    fun netTypeOf(key: String): String? = CellKeys.netTypeOf(key)

    /** The key of a contract cell, or null when the cell has no key. See [CellKeys.fromProto]. */
    fun of(cell: ProtoCellKey): String? = CellKeys.fromProto(cell)

    /** The contract cell of a valid [key], or null. See [CellKeys.toProto]. */
    fun toProto(key: String): ProtoCellKey? = CellKeys.toProto(key)
}
