package dev.nightjar.mast.store.export.collect

import dev.nightjar.mast.core.api.store.ArrivalRecord
import dev.nightjar.mast.dal.api.plugin.SimSlot
import dev.nightjar.mast.store.api.DownloadRow
import dev.nightjar.mast.store.api.IncidentGateRow
import dev.nightjar.mast.store.export.chain.JsonArray
import dev.nightjar.mast.store.export.chain.JsonInt
import dev.nightjar.mast.store.export.chain.JsonNull
import dev.nightjar.mast.store.export.chain.JsonObject
import dev.nightjar.mast.store.export.chain.JsonString
import dev.nightjar.mast.store.export.chain.JsonValue
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class LocationFieldsTest {

    private fun download(path: String = "/t/1", regionBox: String? = null) = RecordData.download(
        DownloadRow(id = 1, tsMs = 0, jobId = "j", purpose = "tiles", host = "h", path = path, bytesIn = 0, regionBox = regionBox),
    )

    /** Resolves a field path of [LocationFields] in [data]. Each `[]` key gives every array element. */
    private fun resolve(data: JsonValue, path: String): List<JsonValue> {
        var nodes = listOf(data)
        for (key in path.split('.')) {
            val isArray = key.endsWith("[]")
            val name = key.removeSuffix("[]")
            nodes = nodes.flatMap { node ->
                val child = (node as? JsonObject)?.fields?.get(name) ?: return@flatMap emptyList()
                if (isArray) (child as? JsonArray)?.items.orEmpty() else listOf(child)
            }
        }
        return nodes
    }

    // ---- Place key ----

    @Test
    fun learnedTwoGGateDetailMovesToPlaceKey() {
        val data = RecordData.incident(
            CollectorFixture.incident(1, openedMs = 0, lastMs = 10),
            emptyList(),
            emptyList(),
            listOf(
                IncidentGateRow(1, RecordData.PLACE_KEY_GATE, 5, detail = "pk-1"),
                IncidentGateRow(1, "second_sim_witness", 6, detail = "2"),
            ),
            emptyList(),
        )
        val gates = (data.fields.getValue("gates") as JsonArray).items.map { it as JsonObject }

        assertEquals(JsonNull, gates[0].fields["detail"])
        assertEquals(JsonString("pk-1"), gates[0].fields["place_key"])
        assertEquals(JsonString("2"), gates[1].fields["detail"])
        assertEquals(JsonNull, gates[1].fields["place_key"])
        assertEquals(listOf<JsonValue>(JsonString("pk-1"), JsonNull), resolve(data, "gates[].place_key"))
    }

    @Test
    fun placeKeyGateIsTheLearnedTwoGGate() {
        assertEquals("two_g_normal_here", RecordData.PLACE_KEY_GATE)
    }

    // ---- Grid box ----

    @Test
    fun regionBoxBecomesScaledIntegersRoundedHalfEven() {
        // 78.00000005 is 780000000.5 units and rounds to the even 780000000. 13.00000015 rounds to 130000002.
        assertEquals(
            GridBoxE7(775_000_000, 122_500_000, 780_000_000, 130_000_002),
            GridBoxE7.parse(" 77.5 ,12.25,78.00000005,13.00000015"),
        )
    }

    @Test
    fun southAboveNorthIsUnreadable() {
        val data = download(regionBox = "0,10,1,5")
        assertEquals(JsonNull, data.fields["region_box"])
        assertEquals(JsonString(RecordData.REGION_BOX_UNREADABLE), data.fields["region_box_state"])
    }

    @Test
    fun validRegionBoxIsExported() {
        val data = download(regionBox = "-180,-90,180,90")
        assertEquals(
            JsonObject("w_e7" to JsonInt(-1_800_000_000), "s_e7" to JsonInt(-900_000_000), "e_e7" to JsonInt(1_800_000_000), "n_e7" to JsonInt(900_000_000)),
            data.fields["region_box"],
        )
        assertEquals(JsonString(RecordData.REGION_BOX_OK), data.fields["region_box_state"])
        for (field in listOf("w_e7", "s_e7", "e_e7", "n_e7")) {
            assertTrue(resolve(data, "region_box.$field").single() is JsonInt)
        }
    }

    @Test
    fun boxAcrossTheAntimeridianIsKept() {
        assertEquals(GridBoxE7(1_790_000_000, 0, -1_790_000_000, 10_000_000), GridBoxE7.parse("179,0,-179,1"))
    }

    @Test
    fun unreadableBoxesGiveNull() {
        val bad = listOf("", "1,2,3", "1,2,3,4,5", "a,2,3,4", "181,0,1,1", "0,-91,1,1", "1e2,0,1,1", "0,0,1,1 2", "0,,1,1")
        for (text in bad) assertNull(GridBoxE7.parse(text), text)
        assertNull(GridBoxE7.parse("1".repeat(201)))
    }

    @Test
    fun absentBoxIsMarkedAbsent() {
        val data = download(regionBox = null)
        assertEquals(JsonNull, data.fields["region_box"])
        assertEquals(JsonString(RecordData.REGION_BOX_ABSENT), data.fields["region_box_state"])
    }

    // ---- Tile path ----

    @Test
    fun tilePathSplitsIntoTemplateAndIndices() {
        val data = download(path = "/tiles/12/2876/1820.pbf")
        assertEquals(JsonString("/tiles/{z}/{x}/{y}.pbf"), data.fields["path"])
        assertEquals(JsonInt(12), data.fields["tile_z"])
        assertEquals(JsonInt(2876), data.fields["tile_x"])
        assertEquals(JsonInt(1820), data.fields["tile_y"])
    }

    @Test
    fun tilePathKeepsQueryAndWorksWithoutExtension() {
        assertEquals(TilePath("/{z}/{x}/{y}?k=abc", 3, 7, 0), TilePath.parse("/3/7/0?k=abc"))
        assertEquals(TilePath("/a/b/{z}/{x}/{y}", 0, 0, 0), TilePath.parse("/a/b/0/0/0"))
    }

    @Test
    fun pathsThatAreNotTilesStayAsStored() {
        val notTiles = listOf("/t/1", "/tiles/12/2876.pbf", "/31/0/0", "/2/4/0", "/2/0/4", "/x/1/2/y", "/1/1/1/1.p.bf", "")
        for (path in notTiles) assertNull(TilePath.parse(path), path)

        val data = download(path = "/t/1")
        assertEquals(JsonString("/t/1"), data.fields["path"])
        assertEquals(JsonNull, data.fields["tile_z"])
        assertEquals(JsonNull, data.fields["tile_x"])
        assertEquals(JsonNull, data.fields["tile_y"])
    }

    // ---- Field map ----

    @Test
    fun everyLocationFieldPathExistsInItsRecord() {
        val incident = RecordData.incident(
            CollectorFixture.incident(1, openedMs = 0, lastMs = 10),
            emptyList(),
            emptyList(),
            listOf(IncidentGateRow(1, RecordData.PLACE_KEY_GATE, 5, detail = "pk-1")),
            emptyList(),
        )
        val samples = mapOf(
            RecordType.INCIDENT to incident,
            RecordType.DOWNLOAD to download(path = "/1/1/1", regionBox = "0,0,1,1"),
            RecordType.ARRIVAL to RecordData.arrival(
                ArrivalRecord(atMs = 5_000, sim = SimSlot(0), mcc = "424", placeName = "AE", reason = "new_country", offMinutes = 10),
            ),
        )
        assertEquals(samples.keys, LocationFields.BY_TYPE.keys)
        for ((type, fields) in LocationFields.BY_TYPE) {
            for (path in fields.keys) {
                assertTrue(resolve(samples.getValue(type), path).isNotEmpty(), "$type $path")
            }
        }
    }

    @Test
    fun typesWithoutLocationGiveEmptyMap() {
        assertEquals(emptyMap<String, LocationKind>(), LocationFields.forType(RecordType.JOURNAL))
        assertEquals(LocationKind.PLACE_KEY, LocationFields.forType(RecordType.INCIDENT)["gates[].place_key"])
    }
}
