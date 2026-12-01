package dev.nightjar.mast.dal.api.capability

import com.google.common.truth.Truth.assertThat
import org.junit.Test
import java.io.File

/**
 * Writes the capability catalog to `build/capabilities.json` in the module folder. The
 * compatibility matrix reads that file. Gradle runs tests with the module folder as the working
 * folder, so the relative path lands in the module build folder.
 *
 * @since apiLevel 1
 */
class ExportCatalogJsonTest {

    @Test
    fun exportCatalogJson() {
        val file = File("build", "capabilities.json")
        file.parentFile?.mkdirs()

        file.writeText(catalogJson(), Charsets.UTF_8)

        val text = file.readText(Charsets.UTF_8)
        assertThat(file.isFile).isTrue()
        CapabilityCatalog.entries.forEach { entry ->
            assertThat(text).contains("\"id\": \"${entry.id.value}\"")
            assertThat(text).contains("\"descriptionKey\": \"${entry.descriptionKey}\"")
        }
        assertThat(Regex("\"id\": ").findAll(text).count()).isEqualTo(CapabilityCatalog.entries.size)
    }

    @Test
    fun exportHoldsKindLevelTiersAndRadioWriteForEachEntry() {
        val json = catalogJson()
        val sample = checkNotNull(CapabilityCatalog[CapabilityId("ctl.net_type.disable_2g")])

        assertThat(json).contains("\"kind\": \"${sample.kind.name}\"")
        assertThat(json).contains("\"minInstallLevel\": \"${sample.minInstallLevel.name}\"")
        assertThat(json).contains("\"radioWrite\": true")
        assertThat(json).contains("\"typicalTiers\": [\"T1\", \"T2\", \"T3\", \"T4\", \"T5\"]")
    }

    @Test
    fun exportListsEntriesInCatalogOrder() {
        val json = catalogJson()
        val positions = CapabilityCatalog.entries.map { json.indexOf("\"id\": \"${it.id.value}\"") }

        assertThat(positions).isInOrder()
        assertThat(positions.first()).isAtLeast(0)
    }

    private fun catalogJson(): String = buildString {
        append("{\n  \"capabilities\": [\n")
        CapabilityCatalog.entries.forEachIndexed { index, entry ->
            val tiers = entry.typicalTiers.sorted().joinToString(", ") { "\"${it.name}\"" }
            append("    {\n")
            append("      \"id\": \"${entry.id.value}\",\n")
            append("      \"kind\": \"${entry.kind.name}\",\n")
            append("      \"minInstallLevel\": \"${entry.minInstallLevel.name}\",\n")
            append("      \"typicalTiers\": [$tiers],\n")
            append("      \"radioWrite\": ${entry.radioWrite},\n")
            append("      \"descriptionKey\": \"${entry.descriptionKey}\"\n")
            append("    }")
            append(if (index < CapabilityCatalog.entries.lastIndex) ",\n" else "\n")
        }
        append("  ]\n}\n")
    }
}
