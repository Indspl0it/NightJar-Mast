package dev.nightjar.mast.backend.aosp.telephony

import dev.nightjar.mast.core.api.model.CellKeys
import nightjar.contract.v1.NetType
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class CellInfoMapperTest {

    @Test
    fun standaloneNrCellCarriesEveryValidField() {
        val observed = CellInfoMapper.map(nrCell(), bandwidthKhz = 100_000, neighbourCount = 2)

        val cell = observed.cell!!
        assertEquals(NetType.NET_TYPE_NR_SA, cell.net_type)
        assertEquals("001", cell.mcc)
        assertEquals("01", cell.mnc)
        assertEquals(4_660, cell.tac_or_lac)
        assertEquals(68_719_476_000L, cell.cell_id)
        assertEquals(503, cell.pci)
        assertEquals(636_666, cell.arfcn)
        assertEquals("n78", cell.band)
        assertEquals(-95, observed.rsrp)
        assertEquals(-11, observed.rsrq)
        assertEquals(12, observed.sinr)
        assertEquals(CellInfoMapper.ABSENT_SIGNAL, observed.rssi)
        assertTrue(observed.serving)
        assertTrue(observed.registered)
        assertEquals(100_000, observed.bandwidth_khz)
        assertEquals(2, observed.neighbour_count)
        assertEquals("nr:001-01:4660:68719476000", CellKeys.fromProto(cell))
    }

    @Test
    fun standaloneNrTimingAdvanceReportedAsUnavailableStaysUnset() {
        val observed = CellInfoMapper.map(nrCell())

        assertNull(observed.timing_advance)
    }

    @Test
    fun nrTimingAdvanceInRangeIsKept() {
        val cell = nrCell(signal = RawSignal.Nr(-95, -11, 12, timingAdvanceMicros = 40))

        assertEquals(40, CellInfoMapper.map(cell).timing_advance)
    }

    @Test
    fun unavailableNrSignalValuesAreAbsentNotNumbers() {
        val cell = nrCell(signal = RawSignal.Nr(UNAVAILABLE, UNAVAILABLE, UNAVAILABLE, UNAVAILABLE))

        val observed = CellInfoMapper.map(cell)

        assertEquals(CellInfoMapper.ABSENT_SIGNAL, observed.rsrp)
        assertEquals(CellInfoMapper.ABSENT_SIGNAL, observed.rsrq)
        assertEquals(CellInfoMapper.ABSENT_SIGNAL, observed.sinr)
        assertNull(observed.timing_advance)
    }

    @Test
    fun outOfRangeSignalValuesAreAbsent() {
        val cell = nrCell(signal = RawSignal.Nr(ssRsrp = -200, ssRsrq = 99, ssSinr = -99, timingAdvanceMicros = -1))

        val observed = CellInfoMapper.map(cell)

        assertEquals(CellInfoMapper.ABSENT_SIGNAL, observed.rsrp)
        assertEquals(CellInfoMapper.ABSENT_SIGNAL, observed.rsrq)
        assertEquals(CellInfoMapper.ABSENT_SIGNAL, observed.sinr)
        assertNull(observed.timing_advance)
    }

    @Test
    fun unavailableCellIdLeavesNoGlobalIdentityAndKeepsTheLocalKey() {
        val observed = CellInfoMapper.map(nrCell(nci = UNAVAILABLE_LONG))

        val cell = observed.cell!!
        assertEquals("", cell.mcc)
        assertEquals("", cell.mnc)
        assertEquals(0, cell.tac_or_lac)
        assertEquals(0L, cell.cell_id)
        assertEquals("nr:local:636666:503", CellKeys.fromProto(cell))
    }

    @Test
    fun unavailableAreaCodeLeavesNoGlobalIdentity() {
        val cell = CellInfoMapper.map(nrCell(tac = UNAVAILABLE)).cell!!

        assertEquals("", cell.mcc)
        assertEquals(0L, cell.cell_id)
    }

    @Test
    fun missingOrMalformedPlmnLeavesNoGlobalIdentity() {
        val invalid = listOf(null to "01", "001" to null, "01" to "01", "001" to "1", "0a1" to "01", "001" to "0001")
        for ((mcc, mnc) in invalid) {
            val cell = CellInfoMapper.map(nrCell(mcc = mcc, mnc = mnc)).cell!!
            assertEquals("", cell.mcc, "mcc=$mcc mnc=$mnc")
            assertEquals(0L, cell.cell_id, "mcc=$mcc mnc=$mnc")
        }
    }

    @Test
    fun threeDigitMncKeepsItsLeadingZero() {
        val cell = CellInfoMapper.map(nrCell(mnc = "001")).cell!!

        assertEquals("001", cell.mnc)
    }

    @Test
    fun unavailableChannelAndPhysicalIdentityStayUnset() {
        val cell = CellInfoMapper.map(nrCell(pci = UNAVAILABLE, nrarfcn = UNAVAILABLE, bands = emptyList())).cell!!

        assertNull(cell.pci)
        assertNull(cell.arfcn)
        assertEquals("", cell.band)
    }

    @Test
    fun invalidBandsAreSkippedForTheFirstValidOne() {
        val cell = CellInfoMapper.map(nrCell(bands = listOf(0, 5_000, 41))).cell!!

        assertEquals("n41", cell.band)
    }

    @Test
    fun unregisteredNrCellTakesTheModeTheTrackerGives() {
        val cell = CellInfoMapper.map(
            nrCell(registered = false, connection = ConnectionStatus.SECONDARY),
            nrNetType = NetType.NET_TYPE_NR_NSA,
        )

        assertEquals(NetType.NET_TYPE_NR_NSA, cell.cell!!.net_type)
        assertFalse(cell.serving)
        assertEquals(0, cell.neighbour_count)
    }

    @Test
    fun lteCellMapsSignalTimingAdvanceAndBand() {
        val observed = CellInfoMapper.map(lteCell())

        val cell = observed.cell!!
        assertEquals(NetType.NET_TYPE_LTE, cell.net_type)
        assertEquals(256L, cell.cell_id)
        assertEquals(1, cell.tac_or_lac)
        assertEquals(101, cell.pci)
        assertEquals(1_650, cell.arfcn)
        assertEquals("B3", cell.band)
        assertEquals(-100, observed.rsrp)
        assertEquals(-10, observed.rsrq)
        assertEquals(8, observed.sinr)
        assertEquals(-70, observed.rssi)
        assertEquals(5, observed.timing_advance)
    }

    @Test
    fun lteValuesOutsideTheirRangeAreUnavailable() {
        val cell = lteCell(
            ci = 268_435_456,
            pci = 504,
            earfcn = -1,
            signal = RawSignal.Lte(rsrp = -141, rsrq = 4, rssnr = 31, rssi = -50, timingAdvance = 1_283),
        )

        val observed = CellInfoMapper.map(cell)

        assertEquals("", observed.cell!!.mcc)
        assertNull(observed.cell!!.pci)
        assertNull(observed.cell!!.arfcn)
        assertEquals(CellInfoMapper.ABSENT_SIGNAL, observed.rsrp)
        assertEquals(CellInfoMapper.ABSENT_SIGNAL, observed.rsrq)
        assertEquals(CellInfoMapper.ABSENT_SIGNAL, observed.sinr)
        assertEquals(CellInfoMapper.ABSENT_SIGNAL, observed.rssi)
        assertNull(observed.timing_advance)
    }

    @Test
    fun wcdmaCellMapsRscpAndEcNo() {
        val observed = CellInfoMapper.map(wcdmaCell())

        val cell = observed.cell!!
        assertEquals(NetType.NET_TYPE_UMTS, cell.net_type)
        assertEquals(40_000L, cell.cell_id)
        assertEquals(300, cell.tac_or_lac)
        assertEquals(200, cell.pci)
        assertEquals(10_700, cell.arfcn)
        assertEquals(-90, observed.rsrp)
        assertEquals(-8, observed.rsrq)
        assertEquals(CellInfoMapper.ABSENT_SIGNAL, observed.sinr)
        assertEquals(CellInfoMapper.ABSENT_SIGNAL, observed.rssi)
        assertNull(observed.timing_advance)
        assertTrue(observed.serving, "A registered cell without a connection status is the serving cell")
    }

    @Test
    fun gsmCellMapsRssiTimingAdvanceAndBsic() {
        val observed = CellInfoMapper.map(gsmCell())

        val cell = observed.cell!!
        assertEquals(NetType.NET_TYPE_GSM, cell.net_type)
        assertEquals(1_234L, cell.cell_id)
        assertEquals(21, cell.pci)
        assertEquals(60, cell.arfcn)
        assertEquals(-80, observed.rssi)
        assertEquals(CellInfoMapper.ABSENT_SIGNAL, observed.rsrp)
        assertEquals(3, observed.timing_advance)
    }

    @Test
    fun gsmUnavailableValuesStayUnset() {
        val signal = RawSignal.Gsm(rssi = UNAVAILABLE, timingAdvance = UNAVAILABLE)

        val observed = CellInfoMapper.map(gsmCell(signal = signal))

        assertEquals(CellInfoMapper.ABSENT_SIGNAL, observed.rssi)
        assertNull(observed.timing_advance)
    }

    @Test
    fun zeroOrOversizedBandwidthIsNotSet() {
        assertNull(CellInfoMapper.map(lteCell(), bandwidthKhz = 0).bandwidth_khz)
        assertNull(CellInfoMapper.map(lteCell(), bandwidthKhz = UNAVAILABLE).bandwidth_khz)
        assertEquals(20_000, CellInfoMapper.map(lteCell(), bandwidthKhz = 20_000).bandwidth_khz)
    }

    @Test
    fun unregisteredCellWithoutStatusIsANeighbour() {
        val observed = CellInfoMapper.map(wcdmaCell(registered = false), neighbourCount = 5)

        assertFalse(observed.serving)
        assertEquals(0, observed.neighbour_count)
    }

    @Test
    fun signalFitsOnlyItsOwnNetworkFamily() {
        val nr = CellInfoMapper.keyOf(nrCell())
        val lte = CellInfoMapper.keyOf(lteCell())

        assertTrue(CellInfoMapper.signalFits(nr, RawSignal.Nr(0, 0, 0, 0)))
        assertFalse(CellInfoMapper.signalFits(nr, RawSignal.Lte(0, 0, 0, 0, 0)))
        assertTrue(CellInfoMapper.signalFits(lte, RawSignal.Lte(0, 0, 0, 0, 0)))
        assertFalse(CellInfoMapper.signalFits(lte, RawSignal.Gsm(0, 0)))
    }

    @Test
    fun longOperatorNamesAreCutAtACharacterBoundaryAndKeepTheirLength() {
        // 200 two-byte characters: 400 UTF-8 bytes.
        val name = "é".repeat(200)

        val names = OperatorNames.of(name, "Short")

        assertEquals(128, names.long.length)
        assertTrue(names.long.toByteArray(Charsets.UTF_8).size <= CellInfoMapper.MAX_NAME_BYTES)
        assertEquals("Short", names.short)
        assertEquals(400, names.length)
    }

    @Test
    fun absentOperatorNamesGiveEmptyText() {
        val names = OperatorNames.of(null, "  ")

        assertEquals("", names.long)
        assertEquals("", names.short)
        assertEquals(0, names.length)
    }
}
