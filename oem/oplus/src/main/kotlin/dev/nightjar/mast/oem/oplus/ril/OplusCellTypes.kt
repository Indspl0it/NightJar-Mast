package dev.nightjar.mast.oem.oplus.ril

import nightjar.contract.v1.NetType

/** The network type of a cell for the OPLUS cell bar. */
object OplusCellTypes {
    /** The network type name of a 5G cell in the cell history. Any other barrable cell is LTE. */
    const val NR: String = "nr"

    /** The contract network type of a cell whose history network type name is [cellNetType]. */
    fun netTypeOf(cellNetType: String): NetType =
        if (cellNetType == NR) NetType.NET_TYPE_NR_SA else NetType.NET_TYPE_LTE
}
