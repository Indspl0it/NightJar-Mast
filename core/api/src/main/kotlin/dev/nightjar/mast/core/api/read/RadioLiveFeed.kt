package dev.nightjar.mast.core.api.read

import dev.nightjar.mast.core.api.model.detection.requireKnown
import dev.nightjar.mast.core.api.model.entity.CellSample
import dev.nightjar.mast.dal.api.plugin.SimSlot
import kotlinx.coroutines.flow.Flow
import nightjar.contract.v1.NetType

/**
 * Live radio data of one SIM for the radio screen.
 *
 * @since apiLevel 1
 */
public interface RadioLiveFeed {
    /**
     * Emits the live radio state of [sim], then a new value each time it changes. When the data
     * sources stop, the last value stays with [RadioLive.stale] set to true.
     *
     * @throws IllegalArgumentException when [sim] is [SimSlot.DEVICE] (see [ReadLimits.oneSim]).
     * @since apiLevel 1
     */
    public fun live(sim: SimSlot): Flow<RadioLive>

    /**
     * Emits the serving cell samples of [sim] in [span], in time order, at most
     * [ReadLimits.MAX_ITEMS] of them (the newest). Emits an empty list when there are none.
     *
     * @throws IllegalArgumentException when [sim] is [SimSlot.DEVICE] (see [ReadLimits.oneSim]).
     * @since apiLevel 1
     */
    public fun signalHistory(sim: SimSlot, span: TimeSpan): Flow<List<CellSample>>
}

/**
 * One component carrier of the connection.
 *
 * @property netType The network type of the carrier.
 * @property band The band name, for example "n78", or null when not known.
 * @property arfcn The channel number, or null when not known.
 * @property bandwidthKhz The bandwidth in kHz, or null when not known.
 * @property primary True for the primary carrier (the anchor).
 * @since apiLevel 1
 */
public data class ComponentCarrier(
    public val netType: NetType,
    public val band: String? = null,
    public val arfcn: Int? = null,
    public val bandwidthKhz: Int? = null,
    public val primary: Boolean = false,
) {
    init {
        requireKnown(netType, "network type")
        require(arfcn == null || arfcn >= 0) { "A channel number cannot be negative: $arfcn" }
        require(bandwidthKhz == null || bandwidthKhz > 0) { "A bandwidth must be more than 0: $bandwidthKhz" }
    }
}

/**
 * One neighbour cell that the phone can hear.
 *
 * @property netType The network type.
 * @property band The band name, or null when not known.
 * @property arfcn The channel number, or null when not known.
 * @property pci The physical cell identity, or null when not known.
 * @property rsrp The received power in dBm, or null when not known.
 * @property tower The tower, when the phone knows it. Null otherwise.
 * @since apiLevel 1
 */
public data class NeighbourCell(
    public val netType: NetType,
    public val band: String? = null,
    public val arfcn: Int? = null,
    public val pci: Int? = null,
    public val rsrp: Double? = null,
    public val tower: TowerRef? = null,
) {
    init {
        requireKnown(netType, "network type")
        require(rsrp == null || rsrp.isFinite()) { "A received power must be a finite number." }
    }
}

/**
 * The live radio state of one SIM.
 *
 * @property sim The SIM.
 * @property subId The Android subscription ID of the SIM, or null when not known.
 * @property carrierName The name of the carrier, or null when not known.
 * @property serving The latest sample of the serving cell, or null when the SIM has no service.
 * @property tower The serving tower, or null when not known.
 * @property encrypted True when the connection is encrypted, false when encryption is off, null
 *   when the app cannot see it.
 * @property carriers The component carriers, with at most one primary carrier.
 * @property neighbours The neighbour cells, the strongest first.
 * @property neighbourCount The number of neighbour cells that the last cell report of the serving
 *   cell listed, at least the size of [neighbours]. 0 when the report listed none. Null when the SIM
 *   has no serving cell.
 * @property updatedMs When the state last changed, in UTC epoch milliseconds.
 * @property stale True when the data sources stopped and this state can be old.
 * @since apiLevel 1
 */
public data class RadioLive(
    public val sim: SimSlot,
    public val subId: Int? = null,
    public val carrierName: String? = null,
    public val serving: CellSample? = null,
    public val tower: TowerRef? = null,
    public val encrypted: Boolean? = null,
    public val carriers: List<ComponentCarrier> = emptyList(),
    public val neighbours: List<NeighbourCell> = emptyList(),
    public val updatedMs: Long,
    public val stale: Boolean = false,
    public val neighbourCount: Int? = null,
) {
    init {
        require(neighbourCount == null || neighbourCount >= 0) { "A count cannot be negative." }
        require(!sim.isDevice) { "Live radio data belongs to one SIM." }
        require(serving == null || serving.sim == sim) { "The serving sample belongs to this SIM." }
        require(carriers.count { it.primary } <= 1) { "A connection has at most one primary carrier." }
        require(updatedMs >= 0) { "An update time cannot be negative: $updatedMs" }
    }

    /**
     * The total bandwidth of all carriers with a known bandwidth, in kHz.
     *
     * @since apiLevel 1
     */
    public val totalBandwidthKhz: Long
        get() = carriers.sumOf { (it.bandwidthKhz ?: 0).toLong() }
}
