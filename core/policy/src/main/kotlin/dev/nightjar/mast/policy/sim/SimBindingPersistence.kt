package dev.nightjar.mast.policy.sim

import dev.nightjar.mast.core.api.model.policy.Level
import dev.nightjar.mast.core.api.security.NjLog
import dev.nightjar.mast.dal.api.plugin.SimSlot
import dev.nightjar.mast.policy.model.FeatureValue
import dev.nightjar.mast.policy.model.PresetEntry
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.withContext
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.StandardCopyOption

/**
 * The stored policy of one SIM card, kept by its SIM serial number hash, so that it applies again
 * when the card comes back, in any slot.
 *
 * @property level The protection level that the user chose for the card.
 * @property overrides The user overrides (shields) of the card, by feature key.
 * @property lastSeenMs When the card was last in a slot, in wall-clock milliseconds. The oldest
 *   record goes first when the store is full.
 */
data class SimPolicyRecord(
    val level: Level,
    val overrides: Map<String, FeatureValue>,
    val lastSeenMs: Long,
)

/**
 * The SIM bindings and the stored policy of each known card.
 *
 * @property bindings The card in each SIM slot, as the lower-case hex of its serial number hash. A
 *   null value means the slot is known to be empty. A slot that is not in the map has no history.
 * @property records The stored policy of each known card, by serial number hash.
 */
data class SimBindingState(
    val bindings: Map<SimSlot, String?>,
    val records: Map<String, SimPolicyRecord>,
) {
    companion object {
        val EMPTY: SimBindingState = SimBindingState(emptyMap(), emptyMap())
    }
}

/** Keeps the SIM bindings across restarts. [FileSimBindingPersistence] is the file implementation. */
interface SimBindingPersistence {
    /** The stored state, or null when nothing is stored or the stored data cannot be read. */
    suspend fun load(): SimBindingState?

    /**
     * Replaces the stored state with [state].
     *
     * @throws IOException when it cannot be stored.
     */
    suspend fun save(state: SimBindingState)
}

/**
 * Keeps the SIM bindings in one JSON file in the app's private storage. It holds keyed hashes of the
 * SIM serial numbers only, never a serial number.
 *
 * A write goes to a temporary file first and then replaces the file, so a crash leaves the old
 * state or the new one. A missing file, a file larger than [MAX_FILE_BYTES] or a file that is not
 * valid reads as nothing stored. A slot, hash, level, feature key or value that is not valid is
 * skipped.
 *
 * @param file The binding file. The app gives a path in its private files folder.
 * @param io The dispatcher for file access. The app injects its IO dispatcher.
 */
class FileSimBindingPersistence(
    private val file: File,
    private val io: CoroutineDispatcher,
) : SimBindingPersistence {

    override suspend fun load(): SimBindingState? = withContext(io) {
        try {
            if (!file.isFile) return@withContext null
            if (file.length() > MAX_FILE_BYTES) {
                NjLog.w(TAG, "The SIM binding file is too large and is ignored.")
                return@withContext null
            }
            decode(JSON.decodeFromString(StoredState.serializer(), file.readText(Charsets.UTF_8)))
        } catch (e: IOException) {
            NjLog.w(TAG, "The SIM binding file cannot be read.", e)
            null
        } catch (e: SerializationException) {
            NjLog.w(TAG, "The SIM binding file is not valid and is ignored.", e)
            null
        } catch (e: IllegalArgumentException) {
            NjLog.w(TAG, "The SIM binding file is not valid and is ignored.", e)
            null
        }
    }

    override suspend fun save(state: SimBindingState) {
        withContext(io) {
            val folder = file.absoluteFile.parentFile ?: throw IOException("The SIM binding file has no folder.")
            if (!folder.isDirectory && !folder.mkdirs()) throw IOException("The SIM binding folder cannot be made.")
            val temp = File(folder, file.name + TEMP_SUFFIX)
            temp.writeText(JSON.encodeToString(StoredState.serializer(), encode(state)), Charsets.UTF_8)
            try {
                Files.move(temp.toPath(), file.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
            } catch (error: IOException) {
                temp.delete()
                throw IOException("The SIM binding file cannot be replaced.", error)
            }
        }
    }

    @Serializable
    private data class StoredRecord(
        @SerialName("level") val level: String,
        @SerialName("overrides") val overrides: Map<String, String> = emptyMap(),
        @SerialName("last_seen_ms") val lastSeenMs: Long = 0L,
    )

    @Serializable
    private data class StoredState(
        // Slot index to card hash. An empty text marks a slot that is known to be empty.
        @SerialName("bindings") val bindings: Map<String, String> = emptyMap(),
        @SerialName("records") val records: Map<String, StoredRecord> = emptyMap(),
    )

    companion object {
        /** The largest binding file that is read. */
        const val MAX_FILE_BYTES: Long = 256 * 1024

        private const val TEMP_SUFFIX: String = ".tmp"
        private const val TAG: String = "FileSimBindingPersistence"
        private val JSON = Json { ignoreUnknownKeys = true }

        private fun encode(state: SimBindingState): StoredState = StoredState(
            bindings = state.bindings.entries.sortedBy { it.key.index }.associate { it.key.index.toString() to (it.value ?: "") },
            records = state.records.toSortedMap().mapValues { (_, record) ->
                StoredRecord(record.level.key, record.overrides.toSortedMap().mapValues { it.value.wire }, record.lastSeenMs)
            },
        )

        private fun decode(raw: StoredState): SimBindingState {
            val bindings = LinkedHashMap<SimSlot, String?>()
            for ((index, hash) in raw.bindings) {
                val slot = index.toIntOrNull()?.takeIf { it in 0 until SimPolicyBinder.MAX_SLOTS }?.let { SimSlot(it) } ?: continue
                bindings[slot] = when {
                    hash.isEmpty() -> null
                    SimPolicyBinder.HASH_HEX.matches(hash) -> hash
                    else -> continue
                }
            }
            val records = LinkedHashMap<String, SimPolicyRecord>()
            for ((hash, stored) in raw.records) {
                if (!SimPolicyBinder.HASH_HEX.matches(hash)) continue
                val level = Level.fromKey(stored.level) ?: continue
                val overrides = stored.overrides.mapNotNull { (key, wire) ->
                    val value = FeatureValue.parse(wire)
                    if (value != null && PresetEntry.FEATURE_KEY.matches(key)) key to value else null
                }.toMap()
                records[hash] = SimPolicyRecord(level, overrides, stored.lastSeenMs)
            }
            return SimBindingState(bindings, records)
        }
    }
}
