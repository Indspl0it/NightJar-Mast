package dev.nightjar.mast.downloader.regions

import org.junit.Test
import java.io.File
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class RegionManifestTest {

    private val key = TestManifests.keyPair.public
    private val aa = TestManifests.region("aa")

    private fun parse(json: String, signKey: java.security.PrivateKey = TestManifests.keyPair.private) =
        TestManifests.signed(json).let { (bytes, _) ->
            RegionManifest.parse(bytes, TestManifests.sign(bytes, signKey), key)
        }

    private fun problemOf(json: String): ManifestProblem = assertIs<ManifestResult.Invalid>(parse(json)).problem

    @Test
    fun aSignedManifestIsAccepted() {
        val result = assertIs<ManifestResult.Valid>(parse(TestManifests.manifestJson(listOf(aa, TestManifests.region("bb")))))
        assertEquals("20261201", result.manifest.build)
        assertEquals(listOf("aa", "bb"), result.manifest.regions.map { it.id })
        assertEquals(aa.sha256, result.manifest.region("aa")?.sha256)
        assertEquals(aa.bytes, result.manifest.region("aa")?.bytes)
        assertNull(result.manifest.region("zz"))
    }

    @Test
    fun aRegionLargerThanTheSizeLimitOfAllRegionFilesIsRefusedAndOneAtTheLimitIsAccepted() {
        val limit = RegionMapController.DEFAULT_CAP_BYTES
        assertEquals(limit, RegionManifest.MAX_REGION_BYTES)
        val eightGiB = 8L * 1024 * 1024 * 1024
        assertEquals(ManifestProblem.BadValue, problemOf(TestManifests.manifestJson(listOf(aa)).replace("\"bytes\":${aa.bytes}", "\"bytes\":$eightGiB")))
        assertEquals(ManifestProblem.BadValue, problemOf(TestManifests.manifestJson(listOf(aa)).replace("\"bytes\":${aa.bytes}", "\"bytes\":${limit + 1}")))
        assertIs<ManifestResult.Valid>(parse(TestManifests.manifestJson(listOf(aa)).replace("\"bytes\":${aa.bytes}", "\"bytes\":$limit")))
    }

    @Test
    fun theManifestThatTheHostToolWritesIsAcceptedWithItsPublicKey() {
        // Written by tools/mapdata (the host job) with a test seed: proves both sides read the same bytes.
        val dir = File("src/test/resources/regions")
        val key = RegionManifest.publicKey(File(dir, "public_key.txt").readText())
        assertNotNull(key)
        val result = RegionManifest.parse(File(dir, "manifest.json").readBytes(), File(dir, "manifest.json.sig").readBytes(), key)
        val manifest = assertIs<ManifestResult.Valid>(result).manifest
        assertEquals(listOf("be", "in-karnataka", "lu"), manifest.regions.map { it.id })
        assertEquals("20261201", manifest.region("lu")?.build)
    }

    @Test
    fun aChangedByteAWrongKeyAndAMissingKeyAreRefusedBeforeAnythingIsRead() {
        val json = TestManifests.manifestJson(listOf(aa))
        val (bytes, signature) = TestManifests.signed(json)
        val changed = bytes.copyOf().also { it[10] = (it[10] + 1).toByte() }
        assertEquals(ManifestProblem.BadSignature, assertIs<ManifestResult.Invalid>(RegionManifest.parse(changed, signature, key)).problem)

        val other = TestManifests.otherKeyPair.public
        assertEquals(ManifestProblem.BadSignature, assertIs<ManifestResult.Invalid>(RegionManifest.parse(bytes, signature, other)).problem)
        assertEquals(ManifestProblem.BadSignature, assertIs<ManifestResult.Invalid>(RegionManifest.parse(bytes, signature, null)).problem)
        assertEquals(ManifestProblem.BadSignature, assertIs<ManifestResult.Invalid>(RegionManifest.parse(bytes, ByteArray(64), key)).problem)
        // A manifest signed by the other key is not the manifest of this app.
        assertEquals(ManifestProblem.BadSignature, assertIs<ManifestResult.Invalid>(parse(json, TestManifests.otherKeyPair.private)).problem)
    }

    @Test
    fun aManifestOrSignatureOverTheSizeLimitIsRefused() {
        val big = ByteArray(RegionManifest.MAX_MANIFEST_BYTES + 1)
        assertEquals(ManifestProblem.TooLarge, assertIs<ManifestResult.Invalid>(RegionManifest.parse(big, ByteArray(64), key)).problem)
        val (bytes, _) = TestManifests.signed(TestManifests.manifestJson(listOf(aa)))
        assertEquals(ManifestProblem.TooLarge, assertIs<ManifestResult.Invalid>(RegionManifest.parse(bytes, ByteArray(65), key)).problem)
    }

    @Test
    fun badJsonAndAnotherSchemaAreRefused() {
        assertEquals(ManifestProblem.BadJson, problemOf("not json"))
        assertEquals(ManifestProblem.BadJson, problemOf("{\"schema\":1}"))
        assertEquals(ManifestProblem.UnknownSchema, problemOf(TestManifests.manifestJson(listOf(aa), schema = 2)))
    }

    @Test
    fun oneBadFieldRefusesTheWholeManifest() {
        fun bad(override: Map<String, String>) = problemOf(
            "{\"schema\":1,\"build\":\"20261201\",\"regions\":[${TestManifests.regionJson(aa, override)}]}",
        )
        for (override in listOf(
            mapOf("id" to "\"A\""),
            mapOf("id" to "\"a/b\""),
            mapOf("id" to "\"-a\""),
            mapOf("id" to "\"${"a".repeat(49)}\""),
            mapOf("build" to "\"1234567890\""),
            mapOf("build" to "\"x\""),
            mapOf("country" to "\"xx\""),
            mapOf("name" to "\" \""),
            mapOf("bytes" to "0"),
            mapOf("bytes" to (RegionManifest.MAX_REGION_BYTES + 1).toString()),
            mapOf("sha256" to "\"${"A".repeat(64)}\""),
            mapOf("sha256" to "\"abc\""),
            mapOf("maxzoom" to "16"),
            mapOf("path" to "\"regions/other/20261201.pmtiles\""),
            mapOf("path" to "\"../regions/aa/20261201.pmtiles\""),
            mapOf("bbox" to "[0.0,0.0,1.0]"),
            mapOf("bbox" to "[-181.0,0.0,1.0,1.0]"),
            mapOf("bbox" to "[0.0,0.0,1.0,91.0]"),
            mapOf("bbox" to "[1.0,0.0,0.0,1.0]"),
            mapOf("bbox" to "[0.0,1.0,1.0,0.0]"),
            mapOf("polygon" to "[]"),
            mapOf("polygon" to "[[[0,0],[1,0],[0,0]]]"),
            // An open ring: first and last point differ.
            mapOf("polygon" to "[[[0,0],[1,0],[1,1],[0,1]]]"),
            // A point outside the bounds.
            mapOf("polygon" to "[[[0,0],[2,0],[2,1],[0,1],[0,0]]]"),
            mapOf("polygon" to "[[[0,0,5],[1,0],[1,1],[0,1],[0,0]]]"),
        )) {
            assertEquals(ManifestProblem.BadValue, bad(override), override.toString())
        }
    }

    @Test
    fun duplicateIdsNoRegionsAndTooManyRegionsAreRefused() {
        assertEquals(ManifestProblem.BadValue, problemOf(TestManifests.manifestJson(listOf(aa, aa))))
        assertEquals(ManifestProblem.BadValue, problemOf(TestManifests.manifestJson(emptyList())))
        assertEquals(ManifestProblem.BadValue, problemOf(TestManifests.manifestJson(listOf(aa), build = "12345678901")))
        val many = (0..RegionManifest.MAX_REGIONS).map { TestManifests.region("r$it") }
        assertEquals(ManifestProblem.BadValue, problemOf(TestManifests.manifestJson(many)))
    }

    @Test
    fun tooManyRingsOrPointsAreRefused() {
        val ring = TestManifests.ring(listOf(0.0, 0.0, 1.0, 1.0))
        val rings = (0..RegionManifest.MAX_RINGS).joinToString(",") { ring }
        assertEquals(
            ManifestProblem.BadValue,
            problemOf(
                "{\"schema\":1,\"build\":\"1\",\"regions\":[${TestManifests.regionJson(aa, mapOf("polygon" to "[$rings]"))}]}",
            ),
        )
        val points = (0 until RegionManifest.MAX_POINTS_PER_REGION).joinToString(",") { "[0.5,0.5]" }
        val long = "[[0,0],$points,[0,0]]"
        assertEquals(
            ManifestProblem.BadValue,
            problemOf(
                "{\"schema\":1,\"build\":\"1\",\"regions\":[${TestManifests.regionJson(aa, mapOf("polygon" to "[$long]"))}]}",
            ),
        )
    }

    @Test
    fun aPublicKeyThatIsNotUsableGivesNull() {
        assertNull(RegionManifest.publicKey(""))
        assertNull(RegionManifest.publicKey("not base64 !!"))
        assertNull(RegionManifest.publicKey("AAAA"))
        assertTrue(RegionManifest.publicKey(File("src/main/assets/regions/manifest_key.txt").readText()) != null)
    }
}
