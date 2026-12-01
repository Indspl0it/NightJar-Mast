package dev.nightjar.mast.policy.triggers.core

import dev.nightjar.mast.core.api.security.NjLog
import dev.nightjar.mast.core.api.trigger.TriggerKind
import dev.nightjar.mast.policy.model.FeatureValue
import dev.nightjar.mast.policy.model.Overlay
import dev.nightjar.mast.policy.model.PresetEntry
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.withContext
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.StandardCopyOption

/**
 * One stored trigger overlay. The frozen policy state has no field for overlays, so the trigger
 * runtime keeps them in its own store.
 *
 * @property triggerId The ID of the trigger.
 * @property kind The kind of the trigger.
 * @property reasonKey The string resource key of the trigger state.
 * @property startMs When the overlay started, in UTC epoch milliseconds.
 * @property untilMs When the overlay ends, in UTC epoch milliseconds, or null when the end is not
 *   known in advance.
 * @property values The feature values, by feature key, in their wire text.
 */
@Serializable
data class StoredOverlay(
    @SerialName("trigger_id") val triggerId: String,
    @SerialName("kind") val kind: TriggerKind,
    @SerialName("reason_key") val reasonKey: String,
    @SerialName("start_ms") val startMs: Long,
    @SerialName("until_ms") val untilMs: Long? = null,
    @SerialName("values") val values: Map<String, String> = emptyMap(),
) {
    /**
     * The overlay that this record restores at [nowMs], or null when it must not be restored: no
     * end time, the end time is reached, the times are not valid, or the trigger ID or a feature
     * value is not valid. A restored overlay never applies after its end time, so a window that
     * passed while the phone was off is never applied late.
     */
    fun restore(nowMs: Long): ActiveTriggerOverlay? {
        val until = untilMs ?: return null
        if (nowMs >= until || startMs > until || startMs < 0) return null
        if (triggerId.isEmpty() || triggerId.length > Overlay.MAX_ID_LENGTH || reasonKey.isBlank()) return null
        val parsed = LinkedHashMap<String, FeatureValue>()
        for ((key, wire) in values) {
            if (!PresetEntry.FEATURE_KEY.matches(key)) return null
            parsed[key] = FeatureValue.parse(wire) ?: return null
        }
        return ActiveTriggerOverlay(
            triggerId = triggerId,
            kind = kind,
            reasonKey = reasonKey,
            startMs = startMs,
            untilMs = until,
            values = parsed,
            dropped = emptySet(),
            restored = true,
        )
    }

    companion object {
        /** The record of [overlay]. */
        fun of(overlay: ActiveTriggerOverlay): StoredOverlay = StoredOverlay(
            triggerId = overlay.triggerId,
            kind = overlay.kind,
            reasonKey = overlay.reasonKey,
            startMs = overlay.startMs,
            untilMs = overlay.untilMs,
            values = overlay.values.mapValues { it.value.wire },
        )
    }
}

/** Keeps the active trigger overlays across restarts. [FileOverlayStore] is the file implementation. */
interface OverlayStore {
    /** The stored overlays. Empty when none are stored or the stored data cannot be read. */
    suspend fun load(): List<StoredOverlay>

    /**
     * Replaces the stored overlays with [overlays].
     *
     * @throws IOException when they cannot be stored.
     */
    suspend fun save(overlays: List<StoredOverlay>)
}

/**
 * Keeps the overlays in one JSON file in the app's private storage.
 *
 * A write goes to a temporary file first and then replaces the file, so a crash leaves the old
 * list or the new one. A missing file, a file larger than [MAX_FILE_BYTES] or a file that is not
 * valid reads as an empty list. At most [MAX_OVERLAYS] records are read or written.
 *
 * @param file The overlay file. The app gives a path in its private files folder.
 * @param io The dispatcher for file access. The app injects its IO dispatcher.
 */
class FileOverlayStore(
    private val file: File,
    private val io: CoroutineDispatcher,
) : OverlayStore {

    override suspend fun load(): List<StoredOverlay> = withContext(io) {
        try {
            if (!file.isFile) return@withContext emptyList()
            if (file.length() > MAX_FILE_BYTES) {
                NjLog.w(TAG, "The overlay file is too large and is ignored.")
                return@withContext emptyList()
            }
            JSON.decodeFromString(LIST, file.readText(Charsets.UTF_8)).take(MAX_OVERLAYS)
        } catch (e: IOException) {
            NjLog.w(TAG, "The overlay file cannot be read.", e)
            emptyList()
        } catch (e: SerializationException) {
            NjLog.w(TAG, "The overlay file is not valid and is ignored.", e)
            emptyList()
        } catch (e: IllegalArgumentException) {
            NjLog.w(TAG, "The overlay file is not valid and is ignored.", e)
            emptyList()
        }
    }

    override suspend fun save(overlays: List<StoredOverlay>) {
        withContext(io) {
            val folder = file.absoluteFile.parentFile ?: throw IOException("The overlay file has no folder.")
            if (!folder.isDirectory && !folder.mkdirs()) throw IOException("The overlay folder cannot be made.")
            val temp = File(folder, file.name + TEMP_SUFFIX)
            temp.writeText(JSON.encodeToString(LIST, overlays.take(MAX_OVERLAYS)), Charsets.UTF_8)
            // File.renameTo does not replace an existing file on every platform. Files.move does.
            try {
                Files.move(temp.toPath(), file.toPath(), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
            } catch (e: IOException) {
                temp.delete()
                throw IOException("The overlay file cannot be replaced.", e)
            }
        }
    }

    companion object {
        /** The largest overlay file that is read. */
        const val MAX_FILE_BYTES: Long = 64 * 1024

        /** The most overlay records. */
        const val MAX_OVERLAYS: Int = 64

        private const val TEMP_SUFFIX: String = ".tmp"
        private const val TAG: String = "FileOverlayStore"
        private val LIST = ListSerializer(StoredOverlay.serializer())
        private val JSON = Json { ignoreUnknownKeys = true }
    }
}
