package dev.nightjar.mast.enforcement.actions.nv_knob_explorer

import android.content.res.AssetManager
import com.charleskorn.kaml.AnchorsAndAliases
import com.charleskorn.kaml.Yaml
import com.charleskorn.kaml.YamlConfiguration
import dev.nightjar.mast.enforcement.descriptor.ActionYamlFlowDepth
import dev.nightjar.mast.enforcement.safety.CanonicalPath
import kotlinx.serialization.Serializable
import java.io.IOException

/**
 * One known modem file of the catalogue.
 *
 * @property path the canonical absolute path.
 * @property area the modem area, for example `lte`.
 * @property description the string resource reference of the description (`@string/...`).
 * @property action the action that can change the file, or null.
 * @property encoding the value encoding, for example `u8_bool`, or `unknown`.
 * @property actionValue the value that [action] sets, as lower-case hexadecimal text, or null.
 * @property seenInFirmware the modem builds where the path was seen.
 */
data class Knob(
    val path: String,
    val area: String,
    val description: String,
    val action: String?,
    val encoding: String,
    val actionValue: String?,
    val seenInFirmware: Set<String>,
)

/**
 * The decoded catalogue.
 *
 * @property knobs the valid entries, by path.
 * @property problems one short text per entry that was dropped.
 */
data class KnobCatalog(val knobs: Map<String, Knob>, val problems: List<String>) {
    companion object {
        /** No catalogue: nothing matches. */
        val EMPTY: KnobCatalog = KnobCatalog(emptyMap(), emptyList())
    }
}

/** Gives the text of the knob catalogue, or null when it cannot be read. */
fun interface KnobCatalogSource {
    suspend fun read(): String?
}

/** Reads the catalogue asset. The app binds it as the [KnobCatalogSource]. */
class AssetKnobCatalogSource(private val assets: AssetManager) : KnobCatalogSource {
    override suspend fun read(): String? = try {
        assets.open(ASSET, AssetManager.ACCESS_STREAMING).use { input ->
            val bytes = input.readNBytes(KnobCatalogDecoder.MAX_TEXT_BYTES + 1)
            if (bytes.size > KnobCatalogDecoder.MAX_TEXT_BYTES) null else bytes.toString(Charsets.UTF_8)
        }
    } catch (e: IOException) {
        null
    }

    companion object {
        /** The asset path of the catalogue. */
        const val ASSET: String = "knobs/nv_knob_explorer.json"
    }
}

/**
 * Decodes the catalogue (JSON, read as YAML flow text). The text is bounded in size, nesting and
 * entry count. An entry with a path that is not canonical, that the IMEI ban covers, or with a bad
 * value is dropped and named in [KnobCatalog.problems].
 */
object KnobCatalogDecoder {
    /** The largest catalogue text. */
    const val MAX_TEXT_BYTES: Int = 256 * 1024

    private const val SCHEMA_VERSION: Int = 1
    private const val MAX_DEPTH: Int = 8
    private const val MAX_KNOBS: Int = 2_048
    private const val MAX_PATH: Int = 255
    private const val MAX_TEXT_FIELD: Int = 128
    private const val MAX_BUILDS: Int = 64
    private const val MAX_VALUE_HEX: Int = 512

    private val yaml = Yaml(
        configuration = YamlConfiguration(
            strictMode = false,
            anchorsAndAliases = AnchorsAndAliases.Forbidden,
        ),
    )

    /** Decodes [text]. Returns null when the text as a whole is not a valid catalogue. */
    fun decode(text: String): KnobCatalog? {
        if (text.length > MAX_TEXT_BYTES) return null
        if (ActionYamlFlowDepth.scan(text, MAX_DEPTH).maxDepth > MAX_DEPTH) return null
        val file = try {
            yaml.decodeFromString(CatalogFile.serializer(), text)
        } catch (e: IllegalArgumentException) {
            // Kaml and kotlinx.serialization report bad input with subclasses of this exception.
            return null
        } catch (e: IllegalStateException) {
            return null
        }
        if (file.schemaVersion != SCHEMA_VERSION || file.knobs.size > MAX_KNOBS) return null
        val knobs = LinkedHashMap<String, Knob>()
        val problems = mutableListOf<String>()
        file.knobs.forEachIndexed { index, entry ->
            val problem = problemOf(entry)
            when {
                problem != null -> problems += "knob $index: $problem"
                entry.path in knobs -> problems += "knob $index: duplicate path"
                else -> knobs[entry.path] = entry.toKnob()
            }
        }
        return KnobCatalog(knobs, problems)
    }

    private fun problemOf(entry: CatalogEntry): String? = when {
        entry.path.length > MAX_PATH || !CanonicalPath.isCanonical(entry.path) -> "path is not canonical"
        listOf(entry.area, entry.description, entry.encoding).any { it.isBlank() || it.length > MAX_TEXT_FIELD } ->
            "a text field is empty or too long"
        entry.action != null && (entry.action.isBlank() || entry.action.length > MAX_TEXT_FIELD) -> "bad action"
        entry.actionValue != null && !isHex(entry.actionValue) -> "actionValue is not hexadecimal"
        !buildsValid(entry.seenInFirmware) -> "bad seenInFirmware"
        else -> null
    }

    private fun buildsValid(builds: List<String>): Boolean =
        builds.size <= MAX_BUILDS && builds.none { it.isBlank() || it.length > MAX_TEXT_FIELD }

    private fun isHex(text: String): Boolean =
        text.length in 2..MAX_VALUE_HEX && text.length % 2 == 0 && text.all { it in '0'..'9' || it in 'a'..'f' }

    private fun CatalogEntry.toKnob(): Knob = Knob(
        path = path,
        area = area,
        description = description,
        action = action,
        encoding = encoding,
        actionValue = actionValue,
        seenInFirmware = seenInFirmware.toSet(),
    )

    @Serializable
    private data class CatalogFile(
        val schemaVersion: Int,
        val knobs: List<CatalogEntry>,
    )

    @Serializable
    private data class CatalogEntry(
        val path: String,
        val area: String,
        val description: String,
        val action: String? = null,
        val encoding: String,
        val actionValue: String? = null,
        val seenInFirmware: List<String> = emptyList(),
    )
}
