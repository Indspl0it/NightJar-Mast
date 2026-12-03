package dev.nightjar.mast.downloader.leak

import dev.nightjar.mast.downloader.audit.OutgoingRequestView
import dev.nightjar.mast.downloader.audit.REGION_HOST
import dev.nightjar.mast.downloader.http.HeaderPolicy
import dev.nightjar.mast.store.api.CellRow
import okhttp3.Request

// Synthetic values only. The PLMN is the test network 001-01, the coordinates lie in open sea.

internal const val TEST_IMSI_VALUE = "001010000000001"
internal const val TEST_IMEI_VALUE = "123450000000017"
internal const val TEST_ICCID_VALUE = "8900101000000000001F"
internal const val TEST_MSISDN_VALUE = "+15550000001"

internal const val CELL_KEY = "lte:001-01:4011:123456"
internal const val CELL_ID = 123_456L
internal const val AREA_CODE = 4011L
internal const val PCI = 271
internal const val ARFCN = 1300

internal const val FIX_LAT = 10.123
internal const val FIX_LON = -30.456

internal const val DAY_MS = 24L * 60 * 60 * 1000

/** A cell of the test network that was last seen at [lastSeenMs]. */
internal fun testCell(
    lastSeenMs: Long,
    key: String = CELL_KEY,
    cid: Long? = CELL_ID,
    tacLac: Long? = AREA_CODE,
    pci: Int? = PCI,
    arfcn: Int? = ARFCN,
    mcc: Int? = 1,
): CellRow = CellRow(
    cellKey = key,
    netType = "lte",
    mcc = mcc,
    mnc = 1,
    tacLac = tacLac,
    cid = cid,
    pci = pci,
    arfcn = arfcn,
    firstSeenMs = lastSeenMs - DAY_MS,
    lastSeenMs = lastSeenMs,
)

/** The test identifiers. */
internal val testIdentifiers = DeviceIdentifierValues(
    imsi = listOf(TEST_IMSI_VALUE),
    imei = listOf(TEST_IMEI_VALUE),
    iccid = listOf(TEST_ICCID_VALUE),
    msisdn = listOf(TEST_MSISDN_VALUE),
)

/** A set with the test cell, the test fix and the test identifiers, built without the store. */
internal fun testSet(extra: SensitiveSetBuilder.() -> Unit = {}): SensitiveSet {
    val builder = SensitiveSetBuilder()
    builder.addNumber(Tokens.digitsOf(TEST_IMSI_VALUE), LeakKind.Imsi)
    builder.addNumber(Tokens.digitsOf(TEST_IMEI_VALUE), LeakKind.Imei)
    builder.addNumber(Tokens.digitsOf(TEST_ICCID_VALUE.trimEnd('F')), LeakKind.Iccid)
    builder.addNumber(Tokens.digitsOf(TEST_MSISDN_VALUE), LeakKind.Msisdn)
    builder.addCellKey(CELL_KEY)
    builder.addNumber(CELL_ID, LeakKind.CellId)
    builder.addNumber(AREA_CODE, LeakKind.AreaCode)
    builder.addPciArfcn(PCI, ARFCN)
    builder.allowCountryCode(1)
    builder.addCoordinate(FIX_LAT, 90.0)
    builder.addCoordinate(FIX_LON, 180.0)
    builder.extra()
    return builder.build(builtAtMonoMs = 0, droppedCells = 0, droppedFixes = 0)
}

/** The view of a GET request to [url] with the fixed user agent and the [headers]. */
internal fun viewOf(url: String, vararg headers: Pair<String, String>): OutgoingRequestView {
    val builder = Request.Builder().url(url).header("User-Agent", HeaderPolicy.USER_AGENT)
    for ((name, value) in headers) builder.header(name, value)
    return OutgoingRequestView.of(builder.build())
}

internal fun regionUrl(region: String, build: String): String = "https://$REGION_HOST/v1/regions/$region/$build.pmtiles"

/** A URL that is not a region file, with [number] as the last path part and an optional [query]. */
internal fun numberUrl(number: String, query: String = ""): String =
    "https://$REGION_HOST/data/$number" + if (query.isEmpty()) "" else "?$query"
