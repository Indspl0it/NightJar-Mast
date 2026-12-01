package dev.nightjar.mast.core.api.model.entity

import dev.nightjar.mast.core.api.model.CellKeys
import dev.nightjar.mast.dal.api.plugin.SimSlot
import nightjar.contract.v1.NetType

/**
 * One radio measurement of the serving cell for one SIM.
 *
 * @property tsMs When the phone took the sample, in UTC epoch milliseconds.
 * @property sim The SIM slot.
 * @property netType The network type of the serving cell.
 * @property band The band name, for example "n78" or "B3", or null when not known.
 * @property arfcn The channel number, or null when not known.
 * @property pci The physical cell identity, or null when not known.
 * @property cellKey The serving cell, in the canonical text form that [CellKeys] defines, or null when not known.
 * @property tac The tracking area code or location area code, or null when not known.
 * @property rsrp The received power in dBm, or null when not known.
 * @property rsrq The received quality in dB, or null when not known.
 * @property sinr The signal to interference and noise ratio in dB, or null when not known.
 * @property ta The timing advance, or null when not known.
 * @property nrState The 5G connection state, as the modem reports it, or null when not known.
 * @property screenOn True when the screen was on.
 * @since apiLevel 1
 */
public data class CellSample(
    public val tsMs: Long,
    public val sim: SimSlot,
    public val netType: NetType,
    public val band: String? = null,
    public val arfcn: Int? = null,
    public val pci: Int? = null,
    public val cellKey: String? = null,
    public val tac: Long? = null,
    public val rsrp: Double? = null,
    public val rsrq: Double? = null,
    public val sinr: Double? = null,
    public val ta: Int? = null,
    public val nrState: String? = null,
    public val screenOn: Boolean,
) {
    init {
        require(!sim.isDevice) { "A cell sample belongs to one SIM." }
        require(cellKey == null || CellKeys.isValid(cellKey)) { "A cell sample needs a canonical cell key." }
    }
}
