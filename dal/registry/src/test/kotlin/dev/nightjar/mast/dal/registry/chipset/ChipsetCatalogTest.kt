package dev.nightjar.mast.dal.registry.chipset

import com.google.common.truth.Truth.assertThat
import com.google.common.truth.Truth.assertWithMessage
import dev.nightjar.mast.dal.registry.lint.JsonArray
import dev.nightjar.mast.dal.registry.lint.JsonObject
import dev.nightjar.mast.dal.registry.lint.JsonParser
import dev.nightjar.mast.dal.registry.lint.JsonString
import dev.nightjar.mast.dal.registry.profile.AssetRead
import dev.nightjar.mast.dal.registry.profile.DataSignatureVerifier
import dev.nightjar.mast.dal.registry.profile.DeviceProfileParser
import dev.nightjar.mast.dal.registry.profile.Ed25519DataVerifier
import dev.nightjar.mast.dal.registry.profile.ProfileAssetSource
import dev.nightjar.mast.dal.registry.profile.ProfileParseResult
import org.junit.Test
import java.io.File
import java.util.concurrent.atomic.AtomicInteger

/** The chipset files: the bundled data, the parser, the loader and the catalog lookups. */
class ChipsetCatalogTest {

    private val catalog = ChipsetTestData.bundled()

    // The bundled files

    @Test
    fun `the bundled catalog holds the three families`() {
        assertThat(catalog.chipsets.map { it.chipset }).containsExactly("mediatek", "qualcomm", "shannon").inOrder()
        assertThat(catalog.rejected).isEmpty()
    }

    @Test
    fun `the Qualcomm file carries the service numbers, names and file tree`() {
        val qualcomm = ChipsetTestData.family("qualcomm")

        assertThat(qualcomm.modemBackend).isEqualTo("qualcomm")
        assertThat(qualcomm.diagQrtrService).isEqualTo(4097L)
        assertThat(qualcomm.coreQrtrServices).containsExactly(4097L, 21L, 36L)
        assertThat(qualcomm.qrtrNames[21L]).isEqualTo("efs")
        assertThat(qualcomm.qrtrNames[36L]).isEqualTo("pdc")
        assertThat(qualcomm.efs?.defaultRoot).isEqualTo("/nv/item_files")
        assertThat(qualcomm.efs?.doNotOpen).containsExactly("/nv/item_files/rfnv", "/nv/item_files/mcfg")
        assertThat(qualcomm.usesF3Map).isTrue()
        assertThat(qualcomm.fallbackProfile).isEqualTo("generic-qualcomm")
        assertThat(qualcomm.uplinkSetupLog).isEqualTo(UplinkSetupLogData(0xB821, 53, setOf("oneplus13-cph2649")))
        assertThat(qualcomm.unverifiedManufacturers).isEmpty()
    }

    @Test
    fun `the Shannon file marks the Tensor maker value as not checked and still matches it`() {
        val shannon = ChipsetTestData.family("shannon")

        assertThat(shannon.unverifiedManufacturers).containsExactly("google")
        assertThat(catalog.byMaker("Google")?.chipset).isEqualTo("shannon")
    }

    @Test
    fun `the families without a modem backend name no service and no file tree`() {
        for (id in listOf("mediatek", "shannon")) {
            val family = ChipsetTestData.family(id)
            assertWithMessage(id).that(family.hasModemBackend).isFalse()
            assertWithMessage(id).that(family.diagQrtrService).isNull()
            assertWithMessage(id).that(family.efs).isNull()
            assertWithMessage(id).that(family.usesF3Map).isFalse()
            assertWithMessage(id).that(family.uplinkSetupLog).isNull()
            assertWithMessage(id).that(family.fallbackProfile).isEqualTo("generic-$id")
        }
    }

    @Test
    fun `the fallback profile of every family is a bundled generic profile of the same chipset`() {
        for (family in catalog.chipsets) {
            val file = File(ChipsetTestData.assetsDir, "devices/${family.fallbackProfile}.json")
            assertWithMessage("${family.fallbackProfile} exists").that(file.isFile).isTrue()
            val result = DeviceProfileParser.parse(file.name, file.readBytes())
            assertThat(result).isInstanceOf(ProfileParseResult.Parsed::class.java)
            val profile = (result as ProfileParseResult.Parsed).profile
            assertWithMessage("chipset of ${family.fallbackProfile}").that(profile.chipset).isEqualTo(family.chipset)
            assertWithMessage("backend of ${family.fallbackProfile}")
                .that(profile.backend).isEqualTo(family.modemBackend ?: "aosp")
        }
    }

    @Test
    fun `the schema and the parser agree on the keys`() {
        val schema = JsonParser().parse(File(ChipsetTestData.assetsDir, "schema/chipset.schema.json").readBytes())
            as JsonObject
        val properties = (schema["properties"] as JsonObject).members
        val required = (schema["required"] as JsonArray).items.map { (it as JsonString).value }.toSet()
        val efs = (properties.getValue("efs") as JsonObject)["properties"] as JsonObject
        val uplink = (properties.getValue("uplink_setup_log") as JsonObject)["properties"] as JsonObject

        assertThat(properties.keys - "\$schema").containsExactlyElementsIn(ChipsetDataParser.KEYS - "\$schema")
        assertThat(required).isEqualTo(setOf("schemaVersion", "chipset", "fallback_profile", "soc_manufacturers"))
        assertThat(efs.members.keys).containsExactlyElementsIn(ChipsetDataParser.EFS_KEYS)
        assertThat(uplink.members.keys).containsExactlyElementsIn(ChipsetDataParser.UPLINK_SETUP_KEYS)
    }

    @Test
    fun `no two families claim the same maker`() {
        val seen = HashMap<String, String>()
        for (family in catalog.chipsets) {
            for (maker in family.socManufacturers + family.socManufacturerContains) {
                val other = seen.put(maker, family.chipset)
                assertWithMessage("maker $maker").that(other ?: family.chipset).isEqualTo(family.chipset)
            }
        }
    }

    // Lookups

    @Test
    fun `a maker finds its family in any case with space around it`() {
        assertThat(catalog.byMaker("QTI")?.chipset).isEqualTo("qualcomm")
        assertThat(catalog.byMaker("  Qualcomm ")?.chipset).isEqualTo("qualcomm")
        assertThat(catalog.byMaker("MediaTek")?.chipset).isEqualTo("mediatek")
        assertThat(catalog.byMaker("MediaTek Inc.")?.chipset).isEqualTo("mediatek")
        assertThat(catalog.byMaker("Samsung")?.chipset).isEqualTo("shannon")
        assertThat(catalog.byMaker("Exynos 2400")?.chipset).isEqualTo("shannon")
        assertThat(catalog.byMaker("Acme Silicon")).isNull()
        assertThat(catalog.byMaker("  ")).isNull()
        assertThat(catalog.byMaker(null)).isNull()
    }

    @Test
    fun `the DIAG service finds the family and another service does not`() {
        assertThat(catalog.byDiagService(listOf(3L, 4097L))?.chipset).isEqualTo("qualcomm")
        assertThat(catalog.byDiagService(listOf(3L, 21L))).isNull()
        assertThat(catalog.byDiagService(emptyList())).isNull()
    }

    @Test
    fun `the backend finds the family and a framework backend finds none`() {
        assertThat(catalog.byBackend("qualcomm")?.chipset).isEqualTo("qualcomm")
        assertThat(catalog.byBackend("aosp")).isNull()
    }

    @Test
    fun `the core services of unknown makers come from the families that have a modem backend only`() {
        assertThat(catalog.supportedCoreServices).containsExactly(4097L, 21L, 36L)
        assertThat(ChipsetCatalog.EMPTY.supportedCoreServices).isEmpty()
    }

    @Test
    fun `the classifier sorts each family and keeps the service answer above the property`() {
        val classifier = dev.nightjar.mast.dal.registry.fallback.ChipsetClassifier(catalog)
        fun family(maker: String?, vararg services: Long) = classifier.classify(
            dev.nightjar.mast.dal.registry.fallback.ChipsetFacts(maker, qrtrFound = services.toList()),
        ).id

        assertThat(family("QTI")).isEqualTo("qualcomm")
        assertThat(family("MediaTek")).isEqualTo("mediatek")
        assertThat(family("Samsung")).isEqualTo("shannon")
        assertThat(family("someoem", 4097L)).isEqualTo("qualcomm")
        assertThat(family("MediaTek", 4097L)).isEqualTo("qualcomm")
        assertThat(family("Samsung", 3L)).isEqualTo("shannon")
        assertThat(family(null, 4097L)).isEqualTo("qualcomm")
        assertThat(family("Acme Silicon")).isEqualTo("other")
        assertThat(family(null)).isEqualTo("unknown")
        assertThat(family("  ")).isEqualTo("unknown")
    }

    // The parser

    private fun valid(vararg overrides: Pair<String, String?>): String {
        val base = linkedMapOf(
            "schemaVersion" to "1",
            "chipset" to "\"acme\"",
            "fallback_profile" to "\"generic-acme\"",
            "soc_manufacturers" to "[\"Acme\"]",
        )
        overrides.forEach { (key, value) -> if (value == null) base.remove(key) else base[key] = value }
        return base.entries.joinToString(prefix = "{", postfix = "}") { "\"${it.key}\": ${it.value}" }
    }

    private fun problems(text: String, expected: String? = "acme"): List<String> {
        val result = ChipsetDataParser.parse(text, expected)
        return (result as? ChipsetParse.Bad)?.problems ?: emptyList()
    }

    @Test
    fun `a minimal file reads with the defaults`() {
        val result = ChipsetDataParser.parse(valid(), "acme") as ChipsetParse.Ok

        assertThat(result.data.socManufacturers).containsExactly("acme")
        assertThat(result.data.modemBackend).isNull()
        assertThat(result.data.diagQrtrService).isNull()
        assertThat(result.data.coreQrtrServices).isEmpty()
        assertThat(result.data.efs).isNull()
        assertThat(result.data.usesF3Map).isFalse()
    }

    @Test
    fun `a file with every key reads`() {
        val text = valid(
            "modem_backend" to "\"qualcomm\"",
            "soc_manufacturer_contains" to "[\"Acme\"]",
            "diag_qrtr_service" to "4294967295",
            "core_qrtr_services" to "[1, 2]",
            "qrtr_names" to "{\"1\": \"first\", \"2\": \"second_one\"}",
            "efs" to "{\"default_root\": \"/data/root\", \"do_not_open\": [\"/data/root/cal\"]}",
            "uses_f3_map" to "true",
            "uplink_setup_log" to "{\"log_code\": 65535, \"length\": 1, \"length_verified_on\": [\"acme-one\"]}",
            "unverified_manufacturers" to "[\"acme\"]",
            "notes" to "[\"a note\"]",
            "\$schema" to "\"https://example.invalid/chipset\"",
        )

        val data = (ChipsetDataParser.parse(text, "acme") as ChipsetParse.Ok).data

        assertThat(data.modemBackend).isEqualTo("qualcomm")
        assertThat(data.diagQrtrService).isEqualTo(4294967295L)
        assertThat(data.qrtrNames).containsExactly(1L, "first", 2L, "second_one")
        assertThat(data.efs).isEqualTo(EfsData("/data/root", setOf("/data/root/cal")))
        assertThat(data.usesF3Map).isTrue()
        assertThat(data.uplinkSetupLog).isEqualTo(UplinkSetupLogData(65535, 1, setOf("acme-one")))
        assertThat(data.unverifiedManufacturers).containsExactly("acme")
    }

    @Test
    fun `the parser refuses an unknown key, a missing key and a wrong file name`() {
        assertThat(problems(valid("extra" to "1"))).contains("Unknown key: extra.")
        assertThat(problems(valid("soc_manufacturers" to null))).contains("Missing key: soc_manufacturers.")
        assertThat(problems(valid(), expected = "other").single()).contains("must match the file name")
    }

    @Test
    fun `the parser refuses bad values`() {
        val bad = listOf(
            valid("schemaVersion" to "2"),
            valid("chipset" to "\"Acme Phone\""),
            valid("modem_backend" to "\"unknown_backend\""),
            valid("modem_backend" to "5"),
            valid("fallback_profile" to "\"/etc/passwd\""),
            valid("soc_manufacturers" to "[\"a\", \"A\"]"),
            valid("soc_manufacturers" to "[1]"),
            valid("soc_manufacturers" to "[\"\"]"),
            valid("soc_manufacturer_contains" to "[\"a\"]"),
            valid("diag_qrtr_service" to "4294967296"),
            valid("diag_qrtr_service" to "-1"),
            valid("diag_qrtr_service" to "\"4097\""),
            valid("core_qrtr_services" to "[1, 1]"),
            valid("core_qrtr_services" to "[1.5]"),
            valid("qrtr_names" to "{\"x\": \"name\"}"),
            valid("qrtr_names" to "{\"1\": \"Bad Name\"}"),
            valid("efs" to "{\"default_root\": \"nv/item_files\", \"do_not_open\": []}"),
            valid("efs" to "{\"default_root\": \"/nv/../etc\", \"do_not_open\": []}"),
            valid("efs" to "{\"default_root\": \"/nv/\", \"do_not_open\": []}"),
            valid("efs" to "{\"default_root\": \"/nv\", \"do_not_open\": [\"/other/x\"]}"),
            valid("efs" to "{\"default_root\": \"/nv\", \"do_not_open\": [\"/nv/a\", \"/nv/a\"]}"),
            valid("efs" to "{\"default_root\": \"/nv\"}"),
            valid("efs" to "{\"default_root\": \"/nv\", \"do_not_open\": [], \"more\": 1}"),
            valid("efs" to "[]"),
            valid("uses_f3_map" to "\"yes\""),
            valid("uplink_setup_log" to "[]"),
            valid("uplink_setup_log" to "{\"length\": 53}"),
            valid("uplink_setup_log" to "{\"log_code\": 47137}"),
            valid("uplink_setup_log" to "{\"log_code\": 65536, \"length\": 53}"),
            valid("uplink_setup_log" to "{\"log_code\": 47137, \"length\": 0}"),
            valid("uplink_setup_log" to "{\"log_code\": 47137, \"length\": 53, \"more\": 1}"),
            valid("uplink_setup_log" to "{\"log_code\": 47137, \"length\": 53, \"length_verified_on\": [\"Bad Id\"]}"),
            valid("uplink_setup_log" to "{\"log_code\": 47137, \"length\": 53, \"length_verified_on\": [\"a\", \"a\"]}"),
            valid("unverified_manufacturers" to "[\"other\"]"),
            valid("unverified_manufacturers" to "[1]"),
        )
        for (text in bad) {
            assertWithMessage(text).that(ChipsetDataParser.parse(text, "acme")).isInstanceOf(ChipsetParse.Bad::class.java)
        }
    }

    @Test
    fun `the parser refuses text that is not one JSON object`() {
        for (text in listOf("", "[]", "null", "{", "{\"a\": 1, \"a\": 2}", "\"text\"")) {
            assertWithMessage(text).that(ChipsetDataParser.parse(text)).isInstanceOf(ChipsetParse.Bad::class.java)
        }
        assertThat(ChipsetDataParser.parse(byteArrayOf(0xC3.toByte()))).isInstanceOf(ChipsetParse.Bad::class.java)
    }

    @Test
    fun `the parser refuses a file over the size limit`() {
        val big = valid("notes" to "[\"" + "x".repeat(ChipsetDataParser.MAX_FILE_BYTES) + "\"]")

        assertThat(ChipsetDataParser.parse(big)).isInstanceOf(ChipsetParse.Bad::class.java)
    }

    // The loader

    private class MapSource(val files: Map<String, ByteArray>, val failList: Boolean = false) : ProfileAssetSource {
        override fun list(dir: String): List<String> {
            if (failList) throw IllegalStateException("closed")
            return files.keys.filter { it.startsWith("$dir/") }.map { it.removePrefix("$dir/") }
        }

        override fun read(path: String, maxBytes: Int): AssetRead {
            val bytes = files[path] ?: return AssetRead.Absent
            return if (bytes.size > maxBytes) AssetRead.TooLarge else AssetRead.Bytes(bytes)
        }
    }

    private val goodSignature = ByteArray(Ed25519DataVerifier.SIGNATURE_BYTES) { 1 }
    private val acceptGood = DataSignatureVerifier { _, signature -> signature.contentEquals(goodSignature) }

    private fun signed(name: String, text: String): Map<String, ByteArray> = mapOf(
        "chipsets/$name.json" to text.toByteArray(),
        "chipsets/$name.json.sig" to goodSignature,
    )

    @Test
    fun `the loader uses a file whose signature matches`() {
        val source = MapSource(signed("acme", valid()))

        val load = ChipsetCatalog.load(source, acceptGood)

        assertThat(load.chipsets.map { it.chipset }).containsExactly("acme")
        assertThat(load.rejected).isEmpty()
    }

    @Test
    fun `the loader rejects a file with a wrong, a short or a missing signature`() {
        val text = valid().toByteArray()
        val wrong = MapSource(mapOf("chipsets/acme.json" to text, "chipsets/acme.json.sig" to ByteArray(64)))
        val short = MapSource(mapOf("chipsets/acme.json" to text, "chipsets/acme.json.sig" to ByteArray(3)))
        val missing = MapSource(mapOf("chipsets/acme.json" to text))

        for (source in listOf(wrong, short, missing)) {
            val load = ChipsetCatalog.load(source, acceptGood)
            assertThat(load.chipsets).isEmpty()
            assertThat(load.rejected).hasSize(1)
        }
    }

    @Test
    fun `without a signing key every file is rejected`() {
        val load = ChipsetCatalog.load(MapSource(signed("acme", valid())), verifier = null)

        assertThat(load.chipsets).isEmpty()
        assertThat(load.rejected.single()).contains("signing key")
    }

    @Test
    fun `a verifier that throws rejects the file and does not crash the loader`() {
        val throwing = DataSignatureVerifier { _, _ -> throw IllegalStateException("provider") }

        val load = ChipsetCatalog.load(MapSource(signed("acme", valid())), throwing)

        assertThat(load.chipsets).isEmpty()
        assertThat(load.rejected).hasSize(1)
    }

    @Test
    fun `one bad file does not hide the good ones`() {
        val files = signed("acme", valid()) + signed("broken", "{") + signed("other", valid("chipset" to "\"wrong\""))

        val load = ChipsetCatalog.load(MapSource(files), acceptGood)

        assertThat(load.chipsets.map { it.chipset }).containsExactly("acme")
        assertThat(load.rejected).hasSize(2)
    }

    @Test
    fun `a folder that cannot be listed gives an empty catalog and one reason`() {
        val load = ChipsetCatalog.load(MapSource(emptyMap(), failList = true), acceptGood)

        assertThat(load.chipsets).isEmpty()
        assertThat(load.rejected).hasSize(1)
    }

    @Test
    fun `the loader reads no more than the file limit`() {
        val files = HashMap<String, ByteArray>()
        for (i in 0 until ChipsetCatalog.MAX_FILES + 3) {
            files += signed("fam$i", valid("chipset" to "\"fam$i\""))
        }

        val load = ChipsetCatalog.load(MapSource(files), acceptGood)

        assertThat(load.chipsets).hasSize(ChipsetCatalog.MAX_FILES)
        assertThat(load.rejected).hasSize(3)
    }

    @Test
    fun `the plain loader reads unsigned files for the tests of the profiles folder`() {
        val load = ChipsetCatalog.load(
            MapSource(mapOf("chipsets/acme.json" to valid().toByteArray())),
            verifier = null,
            requireSignature = false,
        )

        assertThat(load.chipsets.map { it.chipset }).containsExactly("acme")
    }

    @Test
    fun `a repeated family id keeps the first one`() {
        val first = ChipsetData("acme", null, "generic-acme", setOf("one"))
        val second = ChipsetData("acme", null, "generic-acme", setOf("two"))

        val built = ChipsetCatalog.of(listOf(first, second))

        assertThat(built.chipsets).containsExactly(first)
        assertThat(built.rejected).hasSize(1)
    }

    @Test
    fun `the lazy catalog loads once when first used and not before`() {
        val calls = AtomicInteger()
        val lazy = ChipsetCatalog.lazily {
            calls.incrementAndGet()
            ChipsetCatalogLoad(listOf(ChipsetData("acme", null, "generic-acme", setOf("acme"))), listOf("note"))
        }
        assertThat(calls.get()).isEqualTo(0)

        assertThat(lazy.byMaker("Acme")?.chipset).isEqualTo("acme")
        assertThat(lazy.get("acme")).isNotNull()
        assertThat(lazy.rejected).containsExactly("note")

        assertThat(calls.get()).isEqualTo(1)
    }
}
