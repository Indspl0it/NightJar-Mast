package dev.nightjar.mast.enforcement.actions.nv_hardening

import dev.nightjar.mast.core.api.action.CanonicalValue
import dev.nightjar.mast.enforcement.safety.CanonicalPath
import kotlinx.serialization.SerializationException
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

/**
 * One modem setting file of a feature, and the value it has while the feature is on.
 *
 * @property path The canonical modem file path. It must also be a writable entry of the device
 *   profile allow-list, or the action refuses the change.
 * @property onValue The value while the feature is on, as lower-case hexadecimal bytes.
 */
data class NvFeatureItem(val path: String, val onValue: String)

/**
 * Which modem setting files each modem hardening feature changes on one device, and to which
 * value. It is device data: it comes from `nvfeatures/<profile>.json` next to the device profiles,
 * never from code. A feature that the map does not name is not supported on this device.
 *
 * @property profileId The device profile that the map belongs to.
 */
class NvFeatureMap(val profileId: String, private val features: Map<String, List<NvFeatureItem>>) {
    /** The files of [featureId], or an empty list when this device has none. */
    fun items(featureId: String): List<NvFeatureItem> = features[featureId].orEmpty()

    /** The feature IDs that the map names. */
    val featureIds: Set<String> get() = features.keys
}

/** Gives the feature map of the matched device profile, or null when it has none or it is not valid. */
fun interface NvFeatureMapSource {
    suspend fun current(): NvFeatureMap?
}

/**
 * Reads a feature map file. Any error refuses the whole file (null), so a damaged file never
 * makes a partial guess:
 * - `schemaVersion` must be 1 and `profile` must be the matched profile.
 * - Feature IDs are lower snake case. Each feature has 1 to [MAX_ITEMS] files.
 * - A path is canonical and absolute, and no path appears twice in the file.
 * - A value is 1 to [MAX_VALUE_BYTES] bytes of lower-case hexadecimal text.
 * - Optional notes for the people who write device profiles: `notes` (file), and `applies` and
 *   `source` (item). `applies` is `live`, `on_modem_restart` or `unknown`. These notes do not change
 *   what the action does: the timing that the bridge uses comes from the device profile.
 */
object NvFeatureMapDecoder {
    /** The largest file, in bytes. */
    const val MAX_FILE_BYTES: Int = 64 * 1024

    /** The most features in one file. */
    const val MAX_FEATURES: Int = 64

    /** The most files of one feature. */
    const val MAX_ITEMS: Int = 16

    /** The largest value of one file. */
    const val MAX_VALUE_BYTES: Int = 4_096

    private const val SCHEMA_VERSION = 1
    private const val MAX_PATH_CHARS = 256
    private const val MAX_NOTE_CHARS = 1_024
    private const val MAX_NOTES = 32
    private val APPLIES = setOf("live", "on_modem_restart", "unknown")
    private val FEATURE_ID = Regex("^[a-z][a-z0-9_]{0,63}$")
    private val JSON = Json { ignoreUnknownKeys = false }

    @Serializable
    private data class FileJson(
        val schemaVersion: Int,
        val profile: String,
        val features: Map<String, List<ItemJson>>,
        val notes: List<String> = emptyList(),
    )

    @Serializable
    private data class ItemJson(
        val path: String,
        val value: String,
        val applies: String? = null,
        val source: String? = null,
    )

    /** The map in [text] for the profile [profileId], or null when the text is not a valid map. */
    @Suppress("ReturnCount")
    fun decode(text: String, profileId: String): NvFeatureMap? {
        if (text.length > MAX_FILE_BYTES) return null
        val file = try {
            JSON.decodeFromString(FileJson.serializer(), text)
        } catch (_: SerializationException) {
            return null
        } catch (_: IllegalArgumentException) {
            return null
        }
        if (file.schemaVersion != SCHEMA_VERSION || file.profile != profileId) return null
        if (file.features.size > MAX_FEATURES) return null
        if (file.notes.size > MAX_NOTES || file.notes.any { !isUsableNote(it) }) return null
        val seen = HashSet<String>()
        val out = LinkedHashMap<String, List<NvFeatureItem>>()
        for ((featureId, items) in file.features) {
            if (!FEATURE_ID.matches(featureId) || items.isEmpty() || items.size > MAX_ITEMS) return null
            out[featureId] = items.map { item ->
                if (!isUsablePath(item.path) || !seen.add(item.path) || !isUsableValue(item.value)) return null
                if (item.applies != null && item.applies !in APPLIES) return null
                if (item.source != null && !isUsableNote(item.source)) return null
                NvFeatureItem(item.path, item.value)
            }
        }
        return NvFeatureMap(profileId, out)
    }

    private fun isUsablePath(path: String): Boolean =
        path.length <= MAX_PATH_CHARS && path.startsWith("/") && CanonicalPath.isCanonical(path)

    private fun isUsableNote(note: String): Boolean = note.isNotBlank() && note.length <= MAX_NOTE_CHARS

    private fun isUsableValue(value: String): Boolean =
        value.isNotEmpty() && value.length <= MAX_VALUE_BYTES * 2 && CanonicalValue.isHexBytes(value)
}
