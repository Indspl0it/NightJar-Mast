package dev.nightjar.mast.dal.registry.lint

import com.google.common.truth.Truth.assertThat
import com.google.common.truth.Truth.assertWithMessage
import dev.nightjar.mast.dal.api.capability.CapabilityCatalog
import dev.nightjar.mast.dal.api.capability.CapabilityId
import org.junit.Test
import java.io.File

/**
 * Lints every device profile and F3 map that the app bundles, with the real event contract. Any
 * linter error fails the unit tests, so a bad profile cannot merge.
 *
 * The files live in the assets of the profiles module: `devices/<name>.json` and `f3maps/<name>.json`. The
 * examples inside the two JSON schemas are linted too, so that the schemas and the linter agree.
 */
class BundledProfilesLintTest {

    private val assets: File = repositoryRoot().resolve("profiles/src/main/assets")

    @Test
    fun theProfilesAssetsFolderExists() {
        // Guards the other tests: a wrong path would lint nothing and pass.
        assertWithMessage("Folder ${assets.path}").that(assets.resolve("schema").isDirectory).isTrue()
    }

    @Test
    fun everyBundledProfileAndF3MapPassesTheLinter() {
        val report = ProfileLinter().lint(sources(DEVICES), sources(F3MAPS))

        assertWithMessage(report.errors.joinToString("\n")).that(report.errors).isEmpty()
    }

    @Test
    fun theSchemaExamplesPassTheLinter() {
        val profiles = examples("device-profile.schema.json").map { example ->
            val id = (example["profile"] as JsonString).value
            LintSource("$DEVICES/$id.json", LintFixtures.toJson(example))
        }
        val maps = examples("f3-map.schema.json").map { example ->
            val id = (example["map"] as JsonString).value
            LintSource("$F3MAPS/$id.json", LintFixtures.toJson(example))
        }
        assertThat(profiles).isNotEmpty()
        assertThat(maps).isNotEmpty()

        val report = ProfileLinter().lint(profiles, maps)

        assertWithMessage(report.errors.joinToString("\n")).that(report.errors).isEmpty()
    }

    @Test
    fun theBundledQualcommProfilesSelectTheMdlogLogTransport() {
        for (name in listOf("generic-qualcomm", "oneplus13-cph2649")) {
            val root = JsonParser().parse(assets.resolve("$DEVICES/$name.json").readBytes()) as JsonObject
            val transports = root["transports"] as JsonObject
            val order = (transports["log_order"] as JsonArray).items.map { (it as JsonString).value }
            assertWithMessage(name).that(order).containsExactly("mdlog")
        }
    }

    @Test
    fun everyUnsupportedCapabilityOfABundledProfileIsInTheCatalog() {
        // The merge ignores an ID that it does not know, so a typo in a profile would silently do nothing.
        val files = assets.resolve(DEVICES).listFiles { f -> f.isFile && f.name.endsWith(".json") }.orEmpty()
        assertThat(files).isNotEmpty()
        for (file in files) {
            val root = JsonParser().parse(file.readBytes()) as JsonObject
            val listed = (root["unsupported_capabilities"] as? JsonArray)?.items.orEmpty()
            for (entry in listed) {
                val id = ((entry as JsonObject)["id"] as JsonString).value
                assertWithMessage("${file.name}: $id").that(CapabilityId(id) in CapabilityCatalog).isTrue()
            }
        }
    }

    @Test
    fun theReferencePhoneListsTheThreeModemRefusedTogglesAsUnsupported() {
        val root = JsonParser().parse(assets.resolve("$DEVICES/oneplus13-cph2649.json").readBytes()) as JsonObject
        val listed = (root["unsupported_capabilities"] as JsonArray).items.associate {
            val entry = it as JsonObject
            (entry["id"] as JsonString).value to (entry["reason"] as JsonString).value
        }
        // The null cipher toggle, and the one capability that both transparency toggles use.
        assertThat(listed).containsExactly(
            "ctl.cipher.require", "modem_unsupported",
            "ctl.transparency.enable", "modem_unsupported",
        )
        // The three old quirk tokens moved into the field.
        assertThat((root["quirks"] as JsonArray).items).isEmpty()
    }

    /** The `*.json` files directly inside [folder], sorted by name, named `<folder>/<file>`. */
    private fun sources(folder: String): List<LintSource> {
        val dir = assets.resolve(folder)
        if (!dir.exists()) return emptyList()
        assertWithMessage("${dir.path} must be a folder").that(dir.isDirectory).isTrue()
        val files = dir.listFiles { file -> file.isFile && file.name.endsWith(".json") }.orEmpty()
        return files.sortedBy { it.name }.map { LintSource("$folder/${it.name}", it.readBytes()) }
    }

    private fun examples(schema: String): List<JsonObject> {
        val root = JsonParser().parse(assets.resolve("schema/$schema").readBytes()) as JsonObject
        val list = root["examples"] as? JsonArray ?: return emptyList()
        return list.items.map { it as JsonObject }
    }

    private companion object {
        const val DEVICES = "devices"
        const val F3MAPS = "f3maps"

        /** The folder that holds `settings.gradle.kts`, found from the test working folder upwards. */
        fun repositoryRoot(): File {
            var dir: File? = File("").absoluteFile
            while (dir != null) {
                if (dir.resolve("settings.gradle.kts").isFile) return dir
                dir = dir.parentFile
            }
            error("No settings.gradle.kts above ${File("").absolutePath}")
        }
    }
}
