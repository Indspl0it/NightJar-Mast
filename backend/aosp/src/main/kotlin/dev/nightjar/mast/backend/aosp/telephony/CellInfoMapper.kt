package dev.nightjar.mast.backend.aosp.telephony

import nightjar.contract.v1.CellKey
import nightjar.contract.v1.CellObserved
import nightjar.contract.v1.NetType

/**
 * Maps framework cells to the contract cell event.
 *
 * Every value is checked against the range that the standard allows for its network type. A
 * value outside that range is unavailable: the framework marks unknown values with
 * `Integer.MAX_VALUE` (`CellInfo.UNAVAILABLE`) or `Long.MAX_VALUE`, and some modems report other
 * out-of-range values. An unavailable value is never stored as a number:
 * - Optional fields (`pci`, `arfcn`, `timing_advance`, `bandwidth_khz`) stay unset.
 * - Signal fields get `Int.MIN_VALUE`, which the contract defines as absent.
 * - The global cell identity (MCC, MNC, area code and cell ID) is set only when all four are
 *   valid. Otherwise MCC and MNC stay empty and the area code and cell ID stay 0, which the
 *   contract reads as "no global ID". The cell is then known only by channel and physical cell
 *   identity.
 *
 * Signal fields per network type: NR SS-RSRP, SS-RSRQ and SS-SINR go to `rsrp`, `rsrq` and
 * `sinr`. LTE RSRP, RSRQ, RSSNR and RSSI go to `rsrp`, `rsrq`, `sinr` and `rssi`. WCDMA RSCP and
 * Ec/No go to `rsrp` and `rsrq`. GSM RSSI goes to `rssi`. The WCDMA scrambling code and the GSM
 * base station identity code go to `pci`.
 */
internal object CellInfoMapper {
    /** The contract value for an absent signal value. */
    const val ABSENT_SIGNAL: Int = Int.MIN_VALUE

    /** Operator names keep at most this many UTF-8 bytes. */
    const val MAX_NAME_BYTES: Int = 256

    /**
     * Returns the cell event body for [cell].
     *
     * @param nrNetType The network type of an NR cell: [NetType.NET_TYPE_NR_SA] or
     *   [NetType.NET_TYPE_NR_NSA]. The tracker decides it from the other cells of the same report.
     * @param bandwidthKhz The downlink bandwidth from the physical channel configuration, or null.
     *   It is validated again here.
     * @param neighbourCount The number of neighbour cells in the same report. Set on the serving
     *   cell only. Neighbour cells carry 0.
     * @param serving True when the cell is the serving cell. The tracker decides it from the whole
     *   report ([servingOf]); alone, a cell is serving by [isServing].
     */
    fun map(
        cell: RawCell,
        nrNetType: NetType = NetType.NET_TYPE_NR_SA,
        bandwidthKhz: Int? = null,
        neighbourCount: Int = 0,
        serving: Boolean = isServing(cell),
    ): CellObserved {
        val names = OperatorNames.of(cell.operatorLong, cell.operatorShort)
        val base = CellObserved(
            cell = keyOf(cell, nrNetType),
            serving = serving,
            registered = cell.registered,
            bandwidth_khz = bandwidthKhz?.takeIf { it in BANDWIDTH_KHZ },
            neighbour_count = if (serving) neighbourCount.coerceAtLeast(0) else 0,
            operator_long = names.long,
            operator_short = names.short,
            name_len = names.length,
        )
        return withSignal(base, cell.signal)
    }

    /**
     * Returns [observed] with the signal values and the timing advance of [signal]. Every value
     * that [signal] does not have a valid number for becomes absent.
     */
    fun withSignal(observed: CellObserved, signal: RawSignal): CellObserved = when (signal) {
        is RawSignal.Nr -> observed.copy(
            rsrp = signal.ssRsrp.orAbsent(NR_SS_RSRP),
            rsrq = signal.ssRsrq.orAbsent(NR_SS_RSRQ),
            sinr = signal.ssSinr.orAbsent(NR_SS_SINR),
            rssi = ABSENT_SIGNAL,
            timing_advance = signal.timingAdvanceMicros.validIn(NR_TIMING_ADVANCE_MICROS),
        )
        is RawSignal.Lte -> observed.copy(
            rsrp = signal.rsrp.orAbsent(LTE_RSRP),
            rsrq = signal.rsrq.orAbsent(LTE_RSRQ),
            sinr = signal.rssnr.orAbsent(LTE_RSSNR),
            rssi = signal.rssi.orAbsent(LTE_RSSI),
            timing_advance = signal.timingAdvance.validIn(LTE_TIMING_ADVANCE),
        )
        is RawSignal.Wcdma -> observed.copy(
            rsrp = signal.rscp.orAbsent(WCDMA_RSCP),
            rsrq = signal.ecNo.orAbsent(WCDMA_EC_NO),
            sinr = ABSENT_SIGNAL,
            rssi = ABSENT_SIGNAL,
            timing_advance = null,
        )
        is RawSignal.Gsm -> observed.copy(
            rsrp = ABSENT_SIGNAL,
            rsrq = ABSENT_SIGNAL,
            sinr = ABSENT_SIGNAL,
            rssi = signal.rssi.orAbsent(GSM_RSSI),
            timing_advance = signal.timingAdvance.validIn(GSM_TIMING_ADVANCE),
        )
    }

    /**
     * True when the signal reading belongs to the same network family as [cell]. The 5G mode
     * does not matter: an NR reading fits both NR cell types.
     */
    fun signalFits(cell: CellKey, signal: RawSignal): Boolean = when (signal) {
        is RawSignal.Nr -> cell.net_type == NetType.NET_TYPE_NR_SA || cell.net_type == NetType.NET_TYPE_NR_NSA
        is RawSignal.Lte -> cell.net_type == NetType.NET_TYPE_LTE
        is RawSignal.Wcdma -> cell.net_type == NetType.NET_TYPE_UMTS
        is RawSignal.Gsm -> cell.net_type == NetType.NET_TYPE_GSM
    }

    /**
     * True for the primary serving cell. When the framework reports no connection status, a
     * registered cell counts as serving.
     */
    fun isServing(cell: RawCell): Boolean = when (cell.connection) {
        ConnectionStatus.PRIMARY -> true
        ConnectionStatus.UNKNOWN -> cell.registered
        ConnectionStatus.SECONDARY, ConnectionStatus.NONE -> false
    }

    /**
     * The serving cell of one report: the primary serving cell, else the first registered cell
     * that is not a secondary leg. In idle mode the modem has no connection, so it reports the
     * cell it camps on as registered with connection status "none". That cell is still the
     * serving cell. Null when the report has neither.
     */
    fun servingOf(cells: List<RawCell>): RawCell? =
        cells.firstOrNull { it.connection == ConnectionStatus.PRIMARY }
            ?: cells.firstOrNull { it.registered && it.connection != ConnectionStatus.SECONDARY }

    /** The validated identity of [cell]. */
    fun keyOf(cell: RawCell, nrNetType: NetType = NetType.NET_TYPE_NR_SA): CellKey = when (cell) {
        is RawCell.Nr -> key(
            netType = if (cell.registered) NetType.NET_TYPE_NR_SA else nrNetType,
            cell = cell,
            area = cell.tac.toLong().validIn(NR_TAC),
            cellId = cell.nci.validIn(NR_NCI),
            pci = cell.pci.validIn(NR_PCI),
            arfcn = cell.nrarfcn.validIn(NR_ARFCN),
            band = bandName(NR_BAND_PREFIX, cell.bands, NR_BANDS),
        )
        is RawCell.Lte -> key(
            netType = NetType.NET_TYPE_LTE,
            cell = cell,
            area = cell.tac.toLong().validIn(LTE_TAC),
            cellId = cell.ci.toLong().validIn(LTE_ECI),
            pci = cell.pci.validIn(LTE_PCI),
            arfcn = cell.earfcn.validIn(LTE_EARFCN),
            band = bandName(LTE_BAND_PREFIX, cell.bands, LTE_BANDS),
        )
        is RawCell.Wcdma -> key(
            netType = NetType.NET_TYPE_UMTS,
            cell = cell,
            area = cell.lac.toLong().validIn(LAC),
            cellId = cell.cid.toLong().validIn(WCDMA_CID),
            pci = cell.psc.validIn(WCDMA_PSC),
            arfcn = cell.uarfcn.validIn(WCDMA_UARFCN),
            band = "",
        )
        is RawCell.Gsm -> key(
            netType = NetType.NET_TYPE_GSM,
            cell = cell,
            area = cell.lac.toLong().validIn(LAC),
            cellId = cell.cid.toLong().validIn(GSM_CID),
            pci = cell.bsic.validIn(GSM_BSIC),
            arfcn = cell.arfcn.validIn(GSM_ARFCN),
            band = "",
        )
    }

    private fun key(
        netType: NetType,
        cell: RawCell,
        area: Long?,
        cellId: Long?,
        pci: Int?,
        arfcn: Int?,
        band: String,
    ): CellKey {
        val plmn = plmnOf(cell.mcc, cell.mnc)
        val global = plmn != null && area != null && cellId != null
        return CellKey(
            net_type = netType,
            mcc = if (global) plmn?.mcc.orEmpty() else "",
            mnc = if (global) plmn?.mnc.orEmpty() else "",
            // The area codes are at most 24 bits, so they fit the signed Int of the field.
            tac_or_lac = if (global) area?.toInt() ?: 0 else 0,
            cell_id = if (global) cellId ?: 0L else 0L,
            pci = pci,
            arfcn = arfcn,
            band = band,
            ntn = false,
        )
    }

    /** The first valid band, for example `n78` or `B3`. Empty when the framework lists none. */
    private fun bandName(prefix: String, bands: List<Int>, valid: IntRange): String =
        bands.firstOrNull { it in valid }?.let { "$prefix$it" }.orEmpty()

    private fun Int.orAbsent(range: IntRange): Int = if (this in range) this else ABSENT_SIGNAL

    private fun Int.validIn(range: IntRange): Int? = takeIf { it in range }

    private fun Long.validIn(range: LongRange): Long? = takeIf { it in range }

    // Ranges from 3GPP and the framework documentation of each getter.
    private val NR_NCI: LongRange = 0L..68_719_476_735L // 36 bits
    private val NR_TAC: LongRange = 0L..16_777_215L // 24 bits
    private val NR_PCI: IntRange = 0..1007
    private val NR_ARFCN: IntRange = 0..3_279_165
    private val NR_BANDS: IntRange = 1..1024
    private val NR_SS_RSRP: IntRange = -156..-31
    private val NR_SS_RSRQ: IntRange = -43..20
    private val NR_SS_SINR: IntRange = -23..40
    private val NR_TIMING_ADVANCE_MICROS: IntRange = 0..1282

    private val LTE_ECI: LongRange = 0L..268_435_455L // 28 bits
    private val LTE_TAC: LongRange = 0L..65_535L
    private val LTE_PCI: IntRange = 0..503
    private val LTE_EARFCN: IntRange = 0..262_143
    private val LTE_BANDS: IntRange = 1..255
    private val LTE_RSRP: IntRange = -140..-43
    private val LTE_RSRQ: IntRange = -34..3
    private val LTE_RSSNR: IntRange = -20..30
    private val LTE_RSSI: IntRange = -113..-51
    private val LTE_TIMING_ADVANCE: IntRange = 0..1282

    private val LAC: LongRange = 0L..65_535L
    private val WCDMA_CID: LongRange = 0L..268_435_455L
    private val WCDMA_PSC: IntRange = 0..511
    private val WCDMA_UARFCN: IntRange = 0..16_383
    private val WCDMA_RSCP: IntRange = -120..-24
    private val WCDMA_EC_NO: IntRange = -24..1

    private val GSM_CID: LongRange = 0L..65_535L
    private val GSM_BSIC: IntRange = 0..63
    private val GSM_ARFCN: IntRange = 0..1023
    private val GSM_RSSI: IntRange = -113..-51
    private val GSM_TIMING_ADVANCE: IntRange = 0..219

    /** A downlink bandwidth in kHz. 0 means "not reported" in the framework. */
    val BANDWIDTH_KHZ: IntRange = 1..400_000

    private const val NR_BAND_PREFIX: String = "n"
    private const val LTE_BAND_PREFIX: String = "B"
}

/**
 * Operator names cut to [CellInfoMapper.MAX_NAME_BYTES] UTF-8 bytes, never inside a character.
 * [length] is the original byte length of the longer name.
 */
internal data class OperatorNames(val long: String, val short: String, val length: Int) {
    companion object {
        fun of(long: String?, short: String?): OperatorNames {
            val longText = long?.trim().orEmpty()
            val shortText = short?.trim().orEmpty()
            val length = maxOf(utf8Length(longText), utf8Length(shortText))
            return OperatorNames(cut(longText), cut(shortText), length)
        }

        private fun utf8Length(text: String): Int = text.toByteArray(Charsets.UTF_8).size

        private fun cut(text: String): String {
            if (utf8Length(text) <= CellInfoMapper.MAX_NAME_BYTES) return text
            val out = StringBuilder()
            var bytes = 0
            var index = 0
            while (index < text.length) {
                val codePoint = text.codePointAt(index)
                val size = String(Character.toChars(codePoint)).toByteArray(Charsets.UTF_8).size
                if (bytes + size > CellInfoMapper.MAX_NAME_BYTES) break
                out.appendCodePoint(codePoint)
                bytes += size
                index += Character.charCount(codePoint)
            }
            return out.toString()
        }
    }
}
