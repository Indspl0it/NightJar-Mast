package dev.nightjar.mast.store.export.redact

import dev.nightjar.mast.store.api.fake.FakeStore
import dev.nightjar.mast.store.export.chain.ChainHash
import dev.nightjar.mast.store.export.chain.JsonArray
import dev.nightjar.mast.store.export.chain.JsonBool
import dev.nightjar.mast.store.export.chain.JsonInt
import dev.nightjar.mast.store.export.chain.JsonNull
import dev.nightjar.mast.store.export.chain.JsonObject
import dev.nightjar.mast.store.export.chain.JsonString
import dev.nightjar.mast.store.export.chain.JsonValue
import dev.nightjar.mast.store.export.chain.Jcs
import dev.nightjar.mast.store.export.collect.CollectedRecord
import dev.nightjar.mast.store.export.collect.CollectorFixture
import dev.nightjar.mast.store.export.collect.ExportSelection
import dev.nightjar.mast.store.export.redact.RedactFixture.IMEI
import dev.nightjar.mast.store.export.redact.RedactFixture.IMEI_MASK
import dev.nightjar.mast.store.export.redact.RedactFixture.IMSI
import dev.nightjar.mast.store.export.redact.RedactFixture.IMSI_MASK
import dev.nightjar.mast.store.export.redact.RedactFixture.MSISDN
import dev.nightjar.mast.store.export.redact.RedactFixture.MSISDN_MASK
import nightjar.contract.v1.GenericEvent
import nightjar.contract.v1.PositionObserved
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.runTest

class RedactionEngineTest {

    private val default = RedactionEngine(RedactionProfile.DEFAULT, RedactFixture.own())
    private val unredacted = RedactionEngine(RedactionProfile.UNREDACTED, RedactFixture.own())

    private fun record(type: String, vararg fields: Pair<String, JsonValue>) = CollectedRecord(type, 1_000, JsonObject(*fields))

    private fun kept(result: RedactionResult): RedactionResult.Kept = assertIs<RedactionResult.Kept>(result)

    private fun data(result: RedactionResult): Map<String, JsonValue> = kept(result).record.data.fields

    // ---- Arrivals --------------------------------------------------------------------------------

    private fun arrival() = record(
        "arrival",
        "ts_ms" to JsonInt(1_000),
        "sim_id" to JsonInt(0),
        "mcc" to JsonString("424"),
        "place_name" to JsonString("AE"),
        "reason" to JsonString("new_country"),
        "off_minutes" to JsonInt(190),
    )

    @Test
    fun anArrivalKeepsItsCountryCodeAndItsPlaceWhenLocationIsIncluded() {
        for (engine in listOf(default, unredacted)) {
            val out = data(engine.redact(arrival()))
            assertEquals(JsonString("424"), out["mcc"])
            assertEquals(JsonString("AE"), out["place_name"])
            assertEquals(JsonInt(190), out["off_minutes"])
        }
    }

    @Test
    fun anArrivalKeepsItsCountryCodeButLosesItsPlaceWhenLocationIsExcluded() {
        for (profile in listOf(RedactionProfile.DEFAULT, RedactionProfile.UNREDACTED)) {
            val engine = RedactionEngine(profile, RedactFixture.own(), includeLocation = false)
            val out = data(engine.redact(arrival()))
            assertEquals(JsonString("424"), out["mcc"])
            assertEquals(JsonNull, out["place_name"])
            assertEquals(JsonString("new_country"), out["reason"])
        }
    }

    // ---- Profiles --------------------------------------------------------------------------------

    @Test
    fun profilesHaveTheirManifestValues() {
        assertEquals("default", RedactionProfile.DEFAULT.manifestValue)
        assertEquals("unredacted", RedactionProfile.UNREDACTED.manifestValue)
    }

    @Test
    fun unredactedKeepsIdentifiersAndLocations() {
        val input = record(
            "event",
            "cell_key" to JsonString("x-$IMSI"),
            "payload_hex" to JsonString(RedactFixture.hex(RedactFixture.ascii(IMSI))),
        )
        assertEquals(RedactionResult.Kept(input, 0, 0), unredacted.redact(input))

        val download = record("download", "region_box" to JsonObject("w_e7" to JsonInt(488_584_123)), "tile_z" to JsonInt(18))
        assertEquals(RedactionResult.Kept(download, 0, 0), unredacted.redact(download))
    }

    @Test
    fun unredactedKeepsRawFiles() {
        val raw = record("raw_file", "path" to JsonString("raw/diag.qmdl2"), "sha256" to JsonString("ab".repeat(32)))
        assertEquals(RedactionResult.Kept(raw, 0, 0), unredacted.redact(raw))
        assertTrue(unredacted.includesRawFile("raw/diag.qmdl2"))
    }

    // ---- SIM manager data --------------------------------------------------------------------

    @Test
    fun simManagerLineIsDroppedInBothProfiles() {
        val line = record("raw_frame", "text" to JsonString("mmgsdi_session.c 812 read ok"))
        assertEquals(RedactionResult.Dropped(DropReason.SIM_MANAGER_DATA), default.redact(line))
        assertEquals(RedactionResult.Dropped(DropReason.SIM_MANAGER_DATA), unredacted.redact(line))
    }

    @Test
    fun simManagerMarkerInAnyCaseOrEncodingIsDropped() {
        val upper = record("event", "cell_key" to JsonString("MMGSDI"))
        val encoded = record("raw_frame", "text" to JsonString("%6Dmgsdi task"))
        val nested = record("cell", "a" to JsonArray(listOf(JsonObject("b" to JsonString("x MmGsDi y")))))
        for (r in listOf(upper, encoded, nested)) {
            assertEquals(RedactionResult.Dropped(DropReason.SIM_MANAGER_DATA), default.redact(r))
            assertEquals(RedactionResult.Dropped(DropReason.SIM_MANAGER_DATA), unredacted.redact(r))
        }
    }

    @Test
    fun simManagerTextInsideBytesIsDropped() {
        val r = record("event", "payload_hex" to JsonString(RedactFixture.hex(RedactFixture.ascii("..MMGSDI.."))))
        assertEquals(RedactionResult.Dropped(DropReason.SIM_MANAGER_DATA), unredacted.redact(r))
    }

    @Test
    fun simManagerFlagIsDropped() {
        val r = record("raw_frame", "mmgsdi" to JsonBool(true), "frame_hex" to JsonString("00"))
        assertEquals(RedactionResult.Dropped(DropReason.SIM_MANAGER_DATA), unredacted.redact(r))
        val notFlagged = record("raw_frame", "mmgsdi_flag_absent" to JsonBool(false))
        assertIs<RedactionResult.Kept>(unredacted.redact(notFlagged))
    }

    @Test
    fun recordNestedTooDeepIsDroppedInBothProfiles() {
        var value: JsonValue = JsonString("leaf")
        repeat(RedactionEngine.MAX_DEPTH + 1) { value = JsonObject("n" to value) }
        val deep = record("cell", "n" to value)
        assertEquals(RedactionResult.Dropped(DropReason.TOO_DEEP), default.redact(deep))
        assertEquals(RedactionResult.Dropped(DropReason.TOO_DEEP), unredacted.redact(deep))

        var shallow: JsonValue = JsonString("leaf")
        repeat(RedactionEngine.MAX_DEPTH - 2) { shallow = JsonObject("n" to shallow) }
        assertIs<RedactionResult.Kept>(default.redact(record("cell", "n" to shallow)))
    }

    // ---- Raw files ---------------------------------------------------------------------------

    @Test
    fun defaultLeavesOutRawFiles() {
        for (path in listOf("raw/diag.qmdl2", "raw/capture.pcap", "raw/notes.bin")) {
            val raw = record("raw_file", "path" to JsonString(path), "sha256" to JsonString("ab".repeat(32)))
            assertEquals(RedactionResult.Dropped(DropReason.RAW_FILE_EXCLUDED), default.redact(raw))
            assertFalse(default.includesRawFile(path))
        }
    }

    // ---- Own identifiers -----------------------------------------------------------------------

    @Test
    fun ownIdentifierInStructureFieldIsMaskedAndOtherFieldsStay() {
        val out = data(
            default.redact(
                record(
                    "event",
                    "id" to JsonInt(100),
                    "ts_ms" to JsonInt(1_700_000_000_000),
                    "cell_key" to JsonString("x-$IMSI"),
                    "backend" to JsonString("qualcomm"),
                    "ts_elapsed_ns" to JsonString("9100000000000000"),
                ),
            ),
        )
        assertEquals(JsonString("x-$IMSI_MASK"), out["cell_key"])
        assertEquals(JsonInt(100), out["id"])
        assertEquals(JsonInt(1_700_000_000_000), out["ts_ms"])
        assertEquals(JsonString("qualcomm"), out["backend"])
        // A structure field is not scanned by the pattern rules.
        assertEquals(JsonString("9100000000000000"), out["ts_elapsed_ns"])
    }

    @Test
    fun integerEqualToAnOwnIdentifierIsMasked() {
        val out = data(default.redact(record("event", "seq" to JsonInt(IMEI.toLong()))))
        assertEquals(JsonString(IMEI_MASK), out["seq"])
    }

    @Test
    fun ownIdentifierInByteFieldIsOverwritten() {
        val identity = RedactFixture.mobileIdentity(IMSI, 0x1)
        val result = kept(default.redact(record("journal", "new_value_hex" to JsonString(RedactFixture.hex(identity)))))
        val hex = (result.record.data.fields["new_value_hex"] as JsonString).value
        assertEquals(identity.size * 2, hex.length)
        assertFalse(RedactFixture.hex(RedactFixture.tbcd(IMSI.drop(1))) in hex)
        assertTrue(result.maskedValues >= 1)
    }

    @Test
    fun byteFieldThatIsNotHexIsScannedAsText() {
        val input = record("event", "type" to JsonInt(7), "payload_hex" to JsonString("not hex $IMSI"))
        val out = data(default.redact(input))
        assertEquals(JsonString("not hex $IMSI_MASK"), out["payload_hex"])
    }

    @Test
    fun byteFieldWithWrongTypeBecomesNull() {
        val result = kept(default.redact(record("event", "payload_hex" to JsonInt(5), "raw_refs_hex" to JsonNull)))
        assertEquals(JsonNull, result.record.data.fields["payload_hex"])
        assertEquals(JsonNull, result.record.data.fields["raw_refs_hex"])
        assertEquals(1, result.maskedValues)
    }

    @Test
    fun percentEncodedIdentifierIsFound() {
        val path = "/q?imsi=" + RedactFixture.percentEncoded(IMSI)
        val out = data(default.redact(record("download", "path" to JsonString(path))))
        assertEquals(JsonString("/q?imsi=$IMSI_MASK"), out["path"])
    }

    // ---- Free text -----------------------------------------------------------------------------

    @Test
    fun freeTextFieldGetsThePatternRules() {
        val out = data(
            default.redact(
                record("journal", "abort_reason" to JsonString("failed for 9876543210 at 48.858412, own +1 555 010 0001")),
            ),
        )
        assertEquals(JsonString("failed for •10 at 48.86, own +$MSISDN_MASK"), out["abort_reason"])
    }

    @Test
    fun freeTextTreeKeepsItsShape() {
        val gates = JsonArray(listOf(JsonObject("gate" to JsonString("attach_window"), "fired" to JsonBool(true), "at" to JsonInt(1_005_000))))
        val out = data(default.redact(record("finding", "gates_evaluated" to gates)))
        assertEquals(gates, out["gates_evaluated"])
    }

    // ---- Locations -----------------------------------------------------------------------------

    @Test
    fun coordinatesAreRoundedToHundredthsOfADegree() {
        val box = JsonObject(
            "w_e7" to JsonInt(488_584_123),
            "s_e7" to JsonInt(-1_224_194_000),
            "e_e7" to JsonInt(50_000),
            "n_e7" to JsonInt(150_000),
        )
        val result = kept(default.redact(record("download", "region_box" to box)))
        val out = result.record.data.fields["region_box"] as JsonObject
        assertEquals(JsonInt(488_600_000), out.fields["w_e7"])
        assertEquals(JsonInt(-1_224_200_000), out.fields["s_e7"])
        // Half-even: 0.005 degree goes to 0, 0.015 degree goes to 0.02.
        assertEquals(JsonInt(0), out.fields["e_e7"])
        assertEquals(JsonInt(200_000), out.fields["n_e7"])
        assertEquals(4, result.roundedLocations)
    }

    @Test
    fun roundedCoordinateIsNotCountedAgain() {
        val result = kept(default.redact(record("download", "region_box" to JsonObject("w_e7" to JsonInt(770_000_000)))))
        assertEquals(JsonInt(770_000_000), (result.record.data.fields["region_box"] as JsonObject).fields["w_e7"])
        assertEquals(0, result.roundedLocations)
    }

    @Test
    fun invalidCoordinateBecomesNull() {
        val box = JsonObject(
            "w_e7" to JsonInt(1_900_000_000),
            "s_e7" to JsonString("12.5"),
            "e_e7" to JsonNull,
            "n_e7" to JsonInt(-1_800_000_000),
        )
        val out = data(default.redact(record("download", "region_box" to box)))["region_box"] as JsonObject
        assertEquals(JsonNull, out.fields["w_e7"])
        assertEquals(JsonNull, out.fields["s_e7"])
        assertEquals(JsonNull, out.fields["e_e7"])
        assertEquals(JsonInt(-1_800_000_000), out.fields["n_e7"])
    }

    @Test
    fun fineTileMovesUpToZoomFifteen() {
        val result = kept(
            default.redact(record("download", "tile_z" to JsonInt(18), "tile_x" to JsonInt(200_000), "tile_y" to JsonInt(100_000))),
        )
        val out = result.record.data.fields
        assertEquals(JsonInt(15), out["tile_z"])
        assertEquals(JsonInt(25_000), out["tile_x"])
        assertEquals(JsonInt(12_500), out["tile_y"])
        assertEquals(1, result.roundedLocations)
    }

    @Test
    fun coarseTileStays() {
        val out = data(default.redact(record("download", "tile_z" to JsonInt(12), "tile_x" to JsonInt(2876), "tile_y" to JsonInt(1820))))
        assertEquals(JsonInt(12), out["tile_z"])
        assertEquals(JsonInt(2876), out["tile_x"])
        assertEquals(JsonInt(1820), out["tile_y"])
    }

    @Test
    fun invalidOrIncompleteTileBecomesNull() {
        val outside = data(default.redact(record("download", "tile_z" to JsonInt(18), "tile_x" to JsonInt(300_000), "tile_y" to JsonInt(1))))
        assertEquals(listOf(JsonNull, JsonNull, JsonNull), listOf(outside["tile_z"], outside["tile_x"], outside["tile_y"]))

        val tooDeep = data(default.redact(record("download", "tile_z" to JsonInt(31), "tile_x" to JsonInt(0), "tile_y" to JsonInt(0))))
        assertEquals(listOf(JsonNull, JsonNull, JsonNull), listOf(tooDeep["tile_z"], tooDeep["tile_x"], tooDeep["tile_y"]))

        val missing = data(default.redact(record("download", "tile_z" to JsonInt(18), "tile_x" to JsonInt(5))))
        assertEquals(JsonNull, missing["tile_z"])
        assertEquals(JsonNull, missing["tile_x"])
        assertFalse("tile_y" in missing)

        val negative = data(default.redact(record("download", "tile_z" to JsonInt(3), "tile_x" to JsonInt(-1), "tile_y" to JsonInt(0))))
        assertEquals(JsonNull, negative["tile_x"])
    }

    @Test
    fun absentTileStaysNullWithoutCount() {
        val result = kept(default.redact(record("download", "tile_z" to JsonNull, "tile_x" to JsonNull, "tile_y" to JsonNull)))
        assertEquals(JsonNull, result.record.data.fields["tile_z"])
        assertEquals(0, result.maskedValues)
    }

    @Test
    fun placeKeyIsRoundedOrMasked() {
        fun gate(placeKey: JsonValue) = record(
            "incident",
            "gates" to JsonArray(listOf(JsonObject("gate_id" to JsonString("two_g_normal_here"), "place_key" to placeKey))),
        )
        fun placeOf(result: RedactionResult): JsonValue =
            ((data(result)["gates"] as JsonArray).items.single() as JsonObject).fields.getValue("place_key")

        assertEquals(JsonString("48.86,2.29"), placeOf(default.redact(gate(JsonString("48.858412,2.294501")))))
        assertEquals(JsonString(MASK), placeOf(default.redact(gate(JsonString("pk-77")))))
        assertEquals(JsonString(MASK), placeOf(default.redact(gate(JsonString("u09tunq")))))
        assertEquals(JsonString(MASK), placeOf(default.redact(gate(JsonString("95.1,2.0")))))
        assertEquals(JsonNull, placeOf(default.redact(gate(JsonNull))))
        assertEquals(JsonNull, placeOf(default.redact(gate(JsonInt(7)))))
    }

    // ---- Unknown fields ------------------------------------------------------------------------

    @Test
    fun unknownFieldsAreRedacted() {
        val out = data(
            default.redact(
                record(
                    "cell",
                    "note" to JsonString("own 15550100001"),
                    "big" to JsonInt(123_456),
                    "negative" to JsonInt(-7_654_321),
                    "small" to JsonInt(42),
                    "flag" to JsonBool(true),
                    "frame_hex" to JsonString(RedactFixture.hex(RedactFixture.ascii("a${IMSI}b"))),
                    "nested" to JsonObject("deep" to JsonString("id 9876543210")),
                    "list" to JsonArray(listOf(JsonInt(1_234_567), JsonNull)),
                ),
            ),
        )
        assertEquals(JsonString("own $MSISDN_MASK"), out["note"])
        assertEquals(JsonString("•56"), out["big"])
        assertEquals(JsonString("•21"), out["negative"])
        assertEquals(JsonInt(42), out["small"])
        assertEquals(JsonBool(true), out["flag"])
        assertEquals(JsonString(RedactFixture.hex(RedactFixture.ascii("a*************01b"))), out["frame_hex"])
        assertEquals(JsonObject("deep" to JsonString("id •10")), out["nested"])
        assertEquals(JsonArray(listOf(JsonString("•67"), JsonNull)), out["list"])
    }

    @Test
    fun unknownFieldOfAKnownTypeIsRedacted() {
        val out = data(default.redact(record("event", "id" to JsonInt(1_234_567), "extra" to JsonInt(1_234_567))))
        assertEquals(JsonInt(1_234_567), out["id"])
        assertEquals(JsonString("•67"), out["extra"])
    }

    // ---- Determinism ---------------------------------------------------------------------------

    @Test
    fun sameRecordGivesTheSameCanonicalOutput() {
        val input = record(
            "journal",
            "abort_reason" to JsonString("x $IMSI 48.858412 deadbeef00"),
            "new_value_hex" to JsonString(RedactFixture.hex(RedactFixture.tbcd(RedactFixture.ICCID))),
        )
        val first = kept(default.redact(input))
        val second = kept(RedactionEngine(RedactionProfile.DEFAULT, RedactFixture.own()).redact(input))
        assertEquals(first, second)
        assertEquals(Jcs.serialize(first.record.data), Jcs.serialize(second.record.data))
    }

    @Test
    fun typeAndTimeAreUnchanged() {
        val result = kept(default.redact(CollectedRecord("restart", 1_070_000, JsonObject("reason" to JsonString("ssr")))))
        assertEquals("restart", result.record.type)
        assertEquals(1_070_000L, result.record.ts)
        assertEquals(JsonString("ssr"), result.record.data.fields["reason"])
    }

    // ---- Event bodies --------------------------------------------------------------------------

    private fun positionEvent(body: ByteArray) = record(
        "event",
        "id" to JsonInt(1),
        "type" to JsonInt(RedactionEngine.POSITION_OBSERVED),
        "payload_hex" to JsonString(ChainHash.toHex(body)),
        "raw_refs_hex" to JsonNull,
    )

    // ---- Location choice -----------------------------------------------------------------------

    private val fixBody = PositionObserved.ADAPTER.encode(
        PositionObserved(
            provider = PositionObserved.Provider.PROVIDER_GNSS,
            lat_e7 = 123_456_789,
            lon_e7 = -45_678_912,
            accuracy_m = 5,
            valid = true,
        ),
    )

    @Test
    fun positionFixIsDroppedInBothProfilesWhenLocationIsNotIncluded() {
        for (profile in RedactionProfile.entries) {
            val engine = RedactionEngine(profile, RedactFixture.own(), includeLocation = false)
            assertEquals(
                RedactionResult.Dropped(DropReason.LOCATION_EXCLUDED),
                engine.redact(positionEvent(fixBody)),
            )
        }
    }

    @Test
    fun positionFixStaysWhenLocationIsIncluded() {
        val withLocation = RedactionEngine(RedactionProfile.DEFAULT, RedactFixture.own(), includeLocation = true)
        assertIs<RedactionResult.Kept>(withLocation.redact(positionEvent(fixBody)))
        val exact = RedactionEngine(RedactionProfile.UNREDACTED, RedactFixture.own(), includeLocation = true)
        val kept = kept(exact.redact(positionEvent(fixBody)))
        assertEquals(JsonString(ChainHash.toHex(fixBody)), kept.record.data.fields["payload_hex"])
    }

    @Test
    fun locationFieldsAreNullWhenLocationIsNotIncluded() {
        for (profile in RedactionProfile.entries) {
            val engine = RedactionEngine(profile, RedactFixture.own(), includeLocation = false)
            val incident = record(
                "incident",
                "gates" to JsonArray(
                    listOf(JsonObject("gate_id" to JsonString("two_g_normal_here"), "place_key" to JsonString("48.85,2.35"))),
                ),
            )
            val gate = ((data(engine.redact(incident))["gates"] as JsonArray).items.single() as JsonObject).fields
            assertEquals(JsonNull, gate["place_key"])
            assertEquals(JsonString("two_g_normal_here"), gate["gate_id"])

            val download = record(
                "download",
                "region_box" to JsonObject("w_e7" to JsonInt(488_584_123)),
                "tile_z" to JsonInt(18),
            )
            val out = data(engine.redact(download))
            assertEquals(JsonNull, out["region_box"])
            assertEquals(JsonNull, out["tile_z"])
        }
    }

    @Test
    fun locationIsIncludedByDefault() {
        assertTrue(default.includeLocation)
    }

    @Test
    fun positionFixInAnEventBodyIsRoundedToHundredthsOfADegree() {
        val fix = PositionObserved(
            provider = PositionObserved.Provider.PROVIDER_GNSS,
            lat_e7 = 123_456_789,
            lon_e7 = -45_678_912,
            accuracy_m = 5,
            valid = true,
        )
        val input = positionEvent(PositionObserved.ADAPTER.encode(fix))
        val result = kept(default.redact(input))
        val hex = (result.record.data.fields["payload_hex"] as JsonString).value
        val bytes = ByteHex.decode(hex)
        assertNotNull(bytes)
        val out = PositionObserved.ADAPTER.decode(bytes)
        assertEquals(123_500_000, out.lat_e7)
        assertEquals(-45_700_000, out.lon_e7)
        assertEquals(RedactionEngine.ROUNDED_ACCURACY_M, out.accuracy_m)
        assertEquals(PositionObserved.Provider.PROVIDER_GNSS, out.provider)
        assertTrue(out.valid)
        assertEquals(1, result.roundedLocations)
        assertEquals(input.data.fields.keys.toList(), result.record.data.fields.keys.toList())
    }

    @Test
    fun coarsePositionFixKeepsItsAccuracy() {
        val fix = PositionObserved(lat_e7 = 488_600_000, lon_e7 = 22_900_000, accuracy_m = 5_000, valid = true)
        val result = kept(default.redact(positionEvent(PositionObserved.ADAPTER.encode(fix))))
        val bytes = ByteHex.decode((result.record.data.fields["payload_hex"] as JsonString).value)
        assertNotNull(bytes)
        val out = PositionObserved.ADAPTER.decode(bytes)
        assertEquals(488_600_000, out.lat_e7)
        assertEquals(22_900_000, out.lon_e7)
        assertEquals(5_000, out.accuracy_m)
        assertEquals(0, result.roundedLocations)
    }

    @Test
    fun positionBodyThatDoesNotDecodeOrIsOutOfRangeBecomesNull() {
        // A varint tag with no value: the body ends too early.
        val truncated = kept(default.redact(positionEvent(byteArrayOf(0x08))))
        assertEquals(JsonNull, truncated.record.data.fields["payload_hex"])
        assertTrue(truncated.maskedValues >= 1)

        val outOfRange = PositionObserved(lat_e7 = 950_000_000, lon_e7 = 0, valid = true)
        val far = kept(default.redact(positionEvent(PositionObserved.ADAPTER.encode(outOfRange))))
        assertEquals(JsonNull, far.record.data.fields["payload_hex"])
    }

    @Test
    fun positionFixIsNotRoundedInTheUnredactedProfile() {
        val fix = PositionObserved(lat_e7 = 123_456_789, lon_e7 = 1, valid = true)
        val input = positionEvent(PositionObserved.ADAPTER.encode(fix))
        assertEquals(RedactionResult.Kept(input, 0, 0), unredacted.redact(input))
    }

    @Test
    fun genericEventBodyTextIsScanned() {
        val body = GenericEvent(type = "note", fields = mapOf("line" to "own $MSISDN", "count" to "3"))
        val input = record(
            "event",
            "type" to JsonInt(RedactionEngine.GENERIC_EVENT),
            "payload_hex" to JsonString(ChainHash.toHex(GenericEvent.ADAPTER.encode(body))),
        )
        val result = kept(default.redact(input))
        val bytes = ByteHex.decode((result.record.data.fields["payload_hex"] as JsonString).value)
        assertNotNull(bytes)
        val out = GenericEvent.ADAPTER.decode(bytes)
        assertEquals("note", out.type)
        assertEquals("own +$MSISDN_MASK", out.fields["line"])
        assertEquals("3", out.fields["count"])
        assertTrue(result.maskedValues >= 1)
    }

    @Test
    fun eventBodyWithoutAnIntegerTypeBecomesNull() {
        val body = JsonString(RedactFixture.hex(byteArrayOf(0x10, 0x01)))
        for (type in listOf<JsonValue?>(null, JsonString("54"), JsonNull, JsonBool(true))) {
            val fields = listOfNotNull(type?.let { "type" to it }, "id" to JsonInt(2), "payload_hex" to body)
            val result = kept(default.redact(record("event", *fields.toTypedArray())))
            assertEquals(JsonNull, result.record.data.fields["payload_hex"], "type $type")
            assertEquals(1, result.maskedValues, "type $type")
        }
        // A null or absent body stays as it is and is not counted.
        val empty = kept(default.redact(record("event", "id" to JsonInt(2), "payload_hex" to JsonNull)))
        assertEquals(JsonNull, empty.record.data.fields["payload_hex"])
        assertEquals(0, empty.maskedValues)
        assertEquals(0, kept(default.redact(record("event", "id" to JsonInt(2)))).maskedValues)
    }

    @Test
    fun positionOrGenericBodyThatIsNotValidHexBecomesNull() {
        val bodies = listOf<JsonValue>(JsonString("not hex 48.858412"), JsonString("ABC"), JsonInt(5))
        for (type in listOf(RedactionEngine.POSITION_OBSERVED, RedactionEngine.GENERIC_EVENT)) {
            for (body in bodies) {
                val result = kept(default.redact(record("event", "type" to JsonInt(type), "payload_hex" to body)))
                assertEquals(JsonNull, result.record.data.fields["payload_hex"], "type $type body $body")
                assertEquals(1, result.maskedValues, "type $type body $body")
            }
        }
    }

    @Test
    fun simManagerFlagWrittenAsTextIsDropped() {
        for (flag in listOf("1", "true", "TRUE", " true ")) {
            val r = record("raw_frame", "frame" to JsonObject("identifier_bearing" to JsonString(flag)))
            assertEquals(RedactionResult.Dropped(DropReason.SIM_MANAGER_DATA), unredacted.redact(r), flag)
        }
        for (flag in listOf("0", "false", "")) {
            val r = record("raw_frame", "frame" to JsonObject("identifier_bearing" to JsonString(flag)))
            assertIs<RedactionResult.Kept>(unredacted.redact(r), flag)
        }
    }

    @Test
    fun otherEventBodiesKeepTheByteScan() {
        val body = RedactFixture.ascii("x${IMSI}y")
        val input = record("event", "type" to JsonInt(7), "payload_hex" to JsonString(RedactFixture.hex(body)))
        val out = data(default.redact(input))
        assertEquals(JsonString(RedactFixture.hex(RedactFixture.ascii("x*************01y"))), out["payload_hex"])
    }

    // ---- Unknown own identifiers ---------------------------------------------------------------

    @Test
    fun byteFieldsBecomeNullWhenTheOwnIdentifiersAreUnknown() {
        val engine = RedactionEngine(RedactionProfile.DEFAULT)
        assertTrue(engine.ownIdentifiersUnknown)
        val result = kept(
            engine.redact(
                record(
                    "event",
                    "id" to JsonInt(3),
                    "type" to JsonInt(7),
                    "payload_hex" to JsonString("00ff"),
                    "raw_refs_hex" to JsonString("01"),
                    "qdb_ref" to JsonNull,
                ),
            ),
        )
        val out = result.record.data.fields
        assertEquals(JsonNull, out["payload_hex"])
        assertEquals(JsonNull, out["raw_refs_hex"])
        assertEquals(JsonInt(3), out["id"])
        assertEquals(2, result.nulledByteFields)
        assertEquals(listOf("id", "type", "payload_hex", "raw_refs_hex", "qdb_ref"), out.keys.toList())
    }

    @Test
    fun unknownOwnIdentifiersFlagIsOnlyForTheDefaultProfileWithoutIdentifiers() {
        assertFalse(default.ownIdentifiersUnknown)
        assertFalse(unredacted.ownIdentifiersUnknown)
        assertFalse(RedactionEngine(RedactionProfile.UNREDACTED).ownIdentifiersUnknown)
        val typed = record("event", "type" to JsonInt(7), "payload_hex" to JsonString("00ff"))
        assertEquals(0, kept(default.redact(typed)).nulledByteFields)
    }

    // ---- Percent escapes -----------------------------------------------------------------------

    @Test
    fun textThatStaysEncodedAfterTheLastRoundIsMaskedWhole() {
        // Four rounds of encoding of "0": three decode rounds leave "%30".
        val fourRounds = "/q?x=%25252530"
        val result = kept(default.redact(record("download", "path" to JsonString(fourRounds))))
        assertEquals(JsonString(MASK), result.record.data.fields["path"])
        assertEquals(1, result.maskedValues)

        val keepField = data(default.redact(record("event", "cell_key" to JsonString(fourRounds))))
        assertEquals(JsonString(MASK), keepField["cell_key"])

        val raw = kept(unredacted.redact(record("event", "cell_key" to JsonString(fourRounds), "seq" to JsonInt(4))))
        assertEquals(JsonString(MASK), raw.record.data.fields["cell_key"])
        assertEquals(JsonInt(4), raw.record.data.fields["seq"])
        assertEquals(1, raw.maskedValues)
    }

    @Test
    fun textEncodedThreeTimesIsDecodedAndRedacted() {
        val threeRounds = "/q?imsi=" + RedactFixture.percentEncoded(IMSI).replace("%", "%2525")
        val out = data(default.redact(record("download", "path" to JsonString(threeRounds))))
        assertEquals(JsonString("/q?imsi=$IMSI_MASK"), out["path"])
    }

    // ---- Field order and SIM manager flags -----------------------------------------------------

    @Test
    fun fieldsKeepTheirOrderAroundTiles() {
        val input = record(
            "download",
            "path" to JsonString("/tiles"),
            "tile_x" to JsonInt(200_000),
            "status" to JsonInt(200),
            "tile_z" to JsonInt(18),
            "tile_y" to JsonInt(100_000),
        )
        val out = data(default.redact(input))
        assertEquals(listOf("path", "tile_x", "status", "tile_z", "tile_y"), out.keys.toList())
        assertEquals(JsonInt(15), out["tile_z"])
    }

    @Test
    fun simManagerFlagAtAnyDepthIsDropped() {
        val nested = record("raw_frame", "frame" to JsonObject("identifier_bearing" to JsonBool(true)))
        val numeric = record("raw_frame", "list" to JsonArray(listOf(JsonObject("identifier_bearing" to JsonInt(1)))))
        val top = record("raw_frame", "identifier_bearing" to JsonBool(true))
        for (r in listOf(nested, numeric, top)) {
            assertEquals(RedactionResult.Dropped(DropReason.SIM_MANAGER_DATA), default.redact(r))
            assertEquals(RedactionResult.Dropped(DropReason.SIM_MANAGER_DATA), unredacted.redact(r))
        }
        val clear = record(
            "raw_frame",
            "frame" to JsonObject("identifier_bearing" to JsonInt(0), "mmgsdi" to JsonBool(false)),
        )
        assertIs<RedactionResult.Kept>(unredacted.redact(clear))
    }

    @Test
    fun simManagerTextInUtf16BytesIsDropped() {
        val le = byteArrayOf(0x41) + "MMGSDI".toByteArray(Charsets.UTF_16LE)
        val be = "mmgsdi".toByteArray(Charsets.UTF_16BE)
        for (bytes in listOf(le, be)) {
            val r = record("event", "payload_hex" to JsonString(RedactFixture.hex(bytes)))
            assertEquals(RedactionResult.Dropped(DropReason.SIM_MANAGER_DATA), unredacted.redact(r))
        }
    }

    // ---- Cell keys -------------------------------------------------------------------------------

    @Test
    fun theDefaultProfileMasksTheCellIdOfACellKeyInEveryRecordType() {
        val key = "lte:001-01:1001:100200345"
        val masked = JsonString("lte:001-01:1001:${MASK}45")
        val cases = listOf(
            "event" to "cell_key",
            "finding" to "cell_key",
            "restart" to "cell_key",
            "incident" to "primary_cell_key",
        )
        for ((type, field) in cases) {
            val out = data(default.redact(record(type, field to JsonString(key))))
            assertEquals(masked, out[field], "$type.$field")
        }
        val incident = record(
            "incident",
            "cells" to JsonArray(listOf(JsonObject("cell_key" to JsonString(key), "role" to JsonString("serving")))),
        )
        val cells = data(default.redact(incident))["cells"] as JsonArray
        assertEquals(masked, (cells.items.single() as JsonObject).fields["cell_key"])
        assertEquals(JsonString("serving"), (cells.items.single() as JsonObject).fields["role"])
    }

    @Test
    fun aMaskedCellKeyReadsLikeTheMaskedClusterOfAFinding() {
        val key = "lte:001-01:1001:100200345"
        val out = data(
            default.redact(
                record("finding", "cell_key" to JsonString(key), "gates_evaluated" to JsonObject("cluster" to JsonString(key))),
            ),
        )
        assertEquals(out["cell_key"], (out["gates_evaluated"] as JsonObject).fields["cluster"])
    }

    @Test
    fun aThreeDigitMncAndTheNetworkTypeStayInTheMaskedKey() {
        val out = data(default.redact(record("event", "cell_key" to JsonString("nr:001-001:102:1000200340"))))
        assertEquals(JsonString("nr:001-001:102:${MASK}40"), out["cell_key"])
    }

    @Test
    fun aCellIdOfTwoDigitsOrFewerIsMaskedInFull() {
        for (id in listOf("7", "42")) {
            val out = data(default.redact(record("event", "cell_key" to JsonString("lte:001-01:1001:$id"))))
            assertEquals(JsonString("lte:001-01:1001:$MASK"), out["cell_key"])
        }
        // Three digits keep the last two, as before.
        val three = data(default.redact(record("event", "cell_key" to JsonString("lte:001-01:1001:123"))))
        assertEquals(JsonString("lte:001-01:1001:${MASK}23"), three["cell_key"])
    }

    @Test
    fun aCellKeyWithoutAGlobalIdNamesNoCellAndStays() {
        val out = data(default.redact(record("event", "cell_key" to JsonString("lte:local:1850:3"))))
        assertEquals(JsonString("lte:local:1850:3"), out["cell_key"])
    }

    @Test
    fun aNullCellKeyStaysNullAndOtherTextInTheFieldIsScrubbed() {
        assertEquals(JsonNull, data(default.redact(record("event", "cell_key" to JsonNull)))["cell_key"])
        val odd = data(default.redact(record("event", "cell_key" to JsonString("call 0123456789012"))))
        assertEquals(JsonString("call ${MASK}12"), odd["cell_key"])
    }

    @Test
    fun theUnredactedProfileKeepsTheWholeCellKey() {
        val input = record("event", "cell_key" to JsonString("lte:001-01:1001:100200345"))
        assertEquals(RedactionResult.Kept(input, 0, 0), unredacted.redact(input))
    }

    // ---- Collector output ----------------------------------------------------------------------

    @Test
    fun everyFieldTheCollectorWritesHasAKind() = runTest {
        val unclassified = collected().flatMap { r -> r.data.fields.flatMap { (k, v) -> unclassified(r.type, k, v) } }
        assertEquals(emptyList(), unclassified)
    }

    @Test
    fun defaultRedactionOfTheGoldenStoreChangesOnlyThePlaceKey() = runTest {
        for (record in collected()) {
            val out = kept(default.redact(record)).record
            if (record.type == "incident") {
                val gates = (out.data.fields["gates"] as JsonArray).items.map { it as JsonObject }
                assertEquals(JsonString(MASK), gates.single { it.fields["gate_id"] == JsonString("two_g_normal_here") }.fields["place_key"])
                assertEquals(record.data.fields - "gates", out.data.fields - "gates")
            } else {
                assertEquals(record, out)
            }
        }
    }

    private suspend fun collected(): List<CollectedRecord> {
        val store = FakeStore()
        CollectorFixture.seedGolden(store)
        return CollectorFixture.collector(store)
            .collect(ExportSelection.Incidents(setOf(10, 11), includeDownloadLog = true), requestedMs = 1_300_000)
            .toList()
    }

    private fun unclassified(type: String, path: String, value: JsonValue): List<String> {
        if (RedactionSchema.kindOf(type, path) != null) return emptyList()
        return when (value) {
            is JsonObject -> value.fields.flatMap { (k, v) -> unclassified(type, "$path.$k", v) }
            is JsonArray -> value.items.flatMap { unclassified(type, "$path[]", it) }
            else -> listOf("$type:$path")
        }
    }
}
