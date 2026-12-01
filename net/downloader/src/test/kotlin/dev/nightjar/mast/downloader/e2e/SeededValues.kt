package dev.nightjar.mast.downloader.e2e

import dev.nightjar.mast.downloader.leak.DeviceIdentifierValues
import dev.nightjar.mast.store.api.CellRow
import dev.nightjar.mast.store.api.LocationFixRow
import kotlin.math.abs

/**
 * The seeded sensitive values of the end-to-end test. They look like real values (full-length
 * identifiers, 28-bit and 36-bit cell identities, 16-bit area codes, fixes with 3 fraction digits),
 * but every one is synthetic: the network is the test network 001-01, the phone number is in the
 * fictional 555 range and the fixes lie in the open Atlantic.
 *
 * The values are chosen so that none of them can be a tile coordinate of the planned boxes (zoom 12
 * and lower, so coordinates up to 4095), which keeps a match in a request a real leak.
 */
internal object SeededValues {
    const val NOW_MS: Long = 1_800_000_000_000L
    private const val DAY_MS: Long = 24L * 60 * 60 * 1000

    const val IMSI: String = "001010000000001"
    const val IMEI: String = "123456000000018"
    const val ICCID: String = "8900101000000000019F"
    const val MSISDN: String = "+15550000001"

    val identifiers: DeviceIdentifierValues = DeviceIdentifierValues(
        imsi = listOf(IMSI),
        imei = listOf(IMEI),
        iccid = listOf(ICCID),
        msisdn = listOf(MSISDN),
    )

    /** A seeded cell: its key, identity, area code and the optional (PCI, channel) pair. */
    class SeededCell(
        val key: String,
        val netType: String,
        val cid: Long,
        val areaCode: Long,
        val pci: Int?,
        val arfcn: Int?,
    ) {
        fun row(lastSeenMs: Long): CellRow = CellRow(
            cellKey = key,
            netType = netType,
            mcc = 1,
            mnc = 1,
            tacLac = areaCode,
            cid = cid,
            pci = pci,
            arfcn = arfcn,
            firstSeenMs = lastSeenMs - DAY_MS,
            lastSeenMs = lastSeenMs,
        )
    }

    val cells: List<SeededCell> = listOf(
        SeededCell(
            "lte:001-01:51234:123456789",
            "lte",
            cid = 123_456_789L,
            areaCode = 51_234L,
            pci = 271,
            arfcn = 1300,
        ),
        SeededCell(
            "nr:001-01:61234:12345678901",
            "nr",
            cid = 12_345_678_901L,
            areaCode = 61_234L,
            pci = 503,
            arfcn = 627_264,
        ),
        SeededCell("gsm:001-01:43210:54321", "gsm", cid = 54_321L, areaCode = 43_210L, pci = null, arfcn = null),
    )

    /** The cells as rows, seen in the last 30 days. */
    fun cellRows(): List<CellRow> = cells.mapIndexed { i, cell -> cell.row(NOW_MS - (i + 1) * DAY_MS) }

    /** The fixes of the last 7 days, in the open sea west of Africa. */
    val fixes: List<Pair<Double, Double>> = listOf(10.123 to -30.456, 10.987 to -29.512, 11.204 to -30.871)

    fun fixRows(): List<LocationFixRow> = fixes.mapIndexed { i, (lat, lon) ->
        LocationFixRow(tsMs = NOW_MS - (i + 1) * DAY_MS / 2, lat = lat, lon = lon, provider = "gps", moving = false)
    }

    /**
     * The decimal forms that must never be in a request: identifiers, cell identities and area codes.
     * Leading zeros are removed, as in [foundIn].
     */
    val decimalForms: Set<String> = buildSet {
        add(IMSI)
        add(IMEI)
        add(IMEI.take(14))
        add(ICCID.trimEnd('F'))
        val msisdn = MSISDN.filter(Char::isDigit)
        add(msisdn)
        add(msisdn.takeLast(10))
        for (cell in cells) {
            add(cell.cid.toString())
            add(cell.areaCode.toString())
        }
    }.map(::withoutLeadingZeros).toSet()

    private fun withoutLeadingZeros(digits: String): String = digits.trimStart('0').ifEmpty { "0" }

    /** The hexadecimal forms of the cell identities and area codes, lower case without leading zeros. */
    val hexForms: Set<String> = cells.flatMap { listOf(it.cid.toString(16), it.areaCode.toString(16)) }.toSet()

    /** The (PCI, channel) pairs. One of them alone is a common small number; both together name a cell. */
    val pciArfcnPairs: Set<Pair<String, String>> =
        cells.mapNotNull { c -> if (c.pci != null && c.arfcn != null) c.pci.toString() to c.arfcn.toString() else null }
            .toSet()

    /** The absolute latitudes and longitudes of the fixes. */
    private val coordinates: List<Double> = fixes.flatMap { (lat, lon) -> listOf(abs(lat), abs(lon)) }

    private val decimalRun = Regex("(?<![0-9])[0-9]+(?![0-9])")
    private val hexRun = Regex("(?<![0-9A-Fa-f])[0-9A-Fa-f]+(?![0-9A-Fa-f])")
    private val fraction = Regex("(?<![0-9.])[0-9]{1,3}\\.[0-9]+")

    /**
     * Every seeded value found in [text], as short descriptions. It is written apart from the
     * production leak scanner on purpose, so the test does not trust the code it checks.
     */
    fun foundIn(text: String): List<String> {
        val found = ArrayList<String>()
        val decimals = decimalRun.findAll(text).map { withoutLeadingZeros(it.value) }.toSet()
        decimals.filter { it in decimalForms }.forEach { found += "decimal $it" }
        hexRun.findAll(text).map { it.value.lowercase().trimStart('0') }.filter { it in hexForms }
            .forEach { found += "hex $it" }
        pciArfcnPairs.filter { (pci, arfcn) -> pci in decimals && arfcn in decimals }
            .forEach { (pci, arfcn) -> found += "pci $pci with channel $arfcn" }
        cells.filter { text.contains(it.key, ignoreCase = true) }.forEach { found += "cell key ${it.key}" }
        fraction.findAll(text).mapNotNull { it.value.toDoubleOrNull() }
            .filter { value -> coordinates.any { abs(it - value) < COORDINATE_PRECISION } }
            .forEach { found += "coordinate $it" }
        return found
    }

    /** A coordinate this close to a fix (0.1 degree) or closer is a location leak. */
    private const val COORDINATE_PRECISION = 0.1
}
