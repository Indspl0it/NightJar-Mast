package dev.nightjar.mast.policy.shields

import dev.nightjar.mast.core.api.security.NjLog
import dev.nightjar.mast.dal.api.plugin.SimSlot
import dev.nightjar.mast.policy.model.FeatureValue
import dev.nightjar.mast.policy.model.PresetEntry
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.SerializationException
import kotlinx.serialization.builtins.MapSerializer
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.json.Json
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.StandardCopyOption

/** The user overrides of every SIM: SIM slot, then feature key, then value. */
typealias OverrideMap = Map<SimSlot, Map<String, FeatureValue>>

/**
 * Keeps the user overrides across restarts. The frozen policy state has no field for overrides, so
 * the shield module keeps them in its own store. [FileOverridePersistence] is the file
 * implementation.
 */
interface OverridePersistence {
    /** The stored overrides. Empty when none are stored or the stored data cannot be read. */
    suspend fun load(): OverrideMap

    /**
     * Replaces the stored overrides with [overrides].
     *
     * @throws IOException when they cannot be stored.
     */
    suspend fun save(overrides: OverrideMap)
}

/**
 * The user overrides (shields) of each SIM.
 *
 * An override belongs to one SIM and one feature. It does not depend on the protection level, so a
 * level change keeps every override. [reset] removes the overrides of one SIM. Each change is
 * stored at once; when the store fails, the change stays in force until the app stops and the
 * call says that it was not stored.
 */
class ShieldOverrideStore(private val persistence: OverridePersistence) {
    private val mutex = Mutex()

    // Makes stores run one at a time, each with the newest overrides.
    private val saveMutex = Mutex()
    private val state = MutableStateFlow<OverrideMap>(emptyMap())
    private var loaded = false

    /** The overrides of every SIM. */
    val overrides: StateFlow<OverrideMap> = state.asStateFlow()

    /** The overrides of [sim], by feature key. */
    fun forSim(sim: SimSlot): Map<String, FeatureValue> = state.value[sim].orEmpty()

    /** Reads the stored overrides. Only the first call reads; later calls do nothing. */
    suspend fun load() {
        mutex.withLock {
            if (loaded) return
            loaded = true
            val stored = try {
                persistence.load()
            } catch (e: CancellationException) {
                throw e
            } catch (e: IOException) {
                NjLog.w(TAG, "The stored overrides cannot be read.", e)
                emptyMap()
            }
            // Changes made before the load win over the stored values.
            state.value = merge(sanitize(stored), state.value)
        }
    }

    /**
     * Sets the override of [featureId] on [sim] to [value], or removes it when [value] is null.
     *
     * @return true when the change is stored, false when it is in force but could not be stored.
     */
    suspend fun set(sim: SimSlot, featureId: String, value: FeatureValue?): Boolean {
        require(PresetEntry.FEATURE_KEY.matches(featureId)) { "Not a feature key: \"$featureId\"" }
        val changed = mutex.withLock {
            val before = state.value
            val simValues = before[sim].orEmpty()
            val next = if (value == null) simValues - featureId else simValues + (featureId to value)
            if (next == simValues) return@withLock false
            require(value == null || next.size <= MAX_OVERRIDES_PER_SIM) { "Too many overrides for one SIM." }
            state.value = if (next.isEmpty()) before - sim else before + (sim to next)
            true
        }
        return !changed || save()
    }

    /**
     * Removes every override of [sim], so its level preset applies again.
     *
     * @return true when the change is stored, false when it is in force but could not be stored.
     */
    suspend fun reset(sim: SimSlot): Boolean {
        val changed = mutex.withLock {
            if (sim !in state.value) return@withLock false
            state.value = state.value - sim
            true
        }
        return !changed || save()
    }

    private suspend fun save(): Boolean = saveMutex.withLock {
        try {
            persistence.save(state.value)
            true
        } catch (e: CancellationException) {
            throw e
        } catch (e: IOException) {
            NjLog.w(TAG, "The overrides could not be stored. They stay in force until the app stops.", e)
            false
        }
    }

    companion object {
        /** The most overrides of one SIM. A feature catalog has far fewer features. */
        const val MAX_OVERRIDES_PER_SIM: Int = 256

        /** The most SIM slots in the store. */
        const val MAX_SIMS: Int = 16

        private const val TAG: String = "ShieldOverrideStore"

        /** [stored] limited to [MAX_SIMS] slots of at most [MAX_OVERRIDES_PER_SIM] overrides each. */
        internal fun sanitize(stored: OverrideMap): OverrideMap = stored.entries
            .sortedBy { it.key.index }
            .take(MAX_SIMS)
            .associate { (sim, values) ->
                sim to values.filterKeys { PresetEntry.FEATURE_KEY.matches(it) }.entries
                    .sortedBy { it.key }
                    .take(MAX_OVERRIDES_PER_SIM)
                    .associate { it.key to it.value }
            }
            .filterValues { it.isNotEmpty() }

        private fun merge(base: OverrideMap, top: OverrideMap): OverrideMap {
            val out = base.toMutableMap()
            for ((sim, values) in top) out[sim] = out[sim].orEmpty() + values
            return out
        }
    }
}

/**
 * Keeps the overrides in one JSON file in the app's private storage: an object of SIM slot index to
 * an object of feature key to value text.
 *
 * A write goes to a temporary file first and then replaces the file, so a crash leaves the old
 * overrides or the new ones. A missing file, a file larger than [MAX_FILE_BYTES] or a file that is
 * not valid reads as no overrides. A slot index, feature key or value that is not valid is skipped.
 *
 * @param file The override file. The app gives a path in its private files folder.
 * @param io The dispatcher for file access. The app injects its IO dispatcher.
 */
class FileOverridePersistence(
    private val file: File,
    private val io: CoroutineDispatcher,
) : OverridePersistence {

    override suspend fun load(): OverrideMap = withContext(io) {
        try {
            if (!file.isFile) return@withContext emptyMap()
            if (file.length() > MAX_FILE_BYTES) {
                NjLog.w(TAG, "The override file is too large and is ignored.")
                return@withContext emptyMap()
            }
            decode(JSON.decodeFromString(FORMAT, file.readText(Charsets.UTF_8)))
        } catch (e: IOException) {
            NjLog.w(TAG, "The override file cannot be read.", e)
            emptyMap()
        } catch (e: SerializationException) {
            NjLog.w(TAG, "The override file is not valid and is ignored.", e)
            emptyMap()
        } catch (e: IllegalArgumentException) {
            NjLog.w(TAG, "The override file is not valid and is ignored.", e)
            emptyMap()
        }
    }

    override suspend fun save(overrides: OverrideMap) {
        withContext(io) {
            val folder = file.absoluteFile.parentFile ?: throw IOException("The override file has no folder.")
            if (!folder.isDirectory && !folder.mkdirs()) throw IOException("The override folder cannot be made.")
            val temp = File(folder, file.name + TEMP_SUFFIX)
            temp.writeText(JSON.encodeToString(FORMAT, encode(overrides)), Charsets.UTF_8)
            // File.renameTo does not replace an existing file on every platform. Files.move does.
            try {
                Files.move(temp.toPath(), file.toPath(), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
            } catch (e: IOException) {
                temp.delete()
                throw IOException("The override file cannot be replaced.", e)
            }
        }
    }

    companion object {
        /** The largest override file that is read. */
        const val MAX_FILE_BYTES: Long = 64 * 1024

        private const val TEMP_SUFFIX: String = ".tmp"
        private const val TAG: String = "FileOverridePersistence"
        private val FORMAT = MapSerializer(String.serializer(), MapSerializer(String.serializer(), String.serializer()))
        private val JSON = Json { ignoreUnknownKeys = true }

        private fun encode(overrides: OverrideMap): Map<String, Map<String, String>> = overrides.entries
            .sortedBy { it.key.index }
            .associate { (sim, values) -> sim.index.toString() to values.toSortedMap().mapValues { it.value.wire } }

        private fun decode(raw: Map<String, Map<String, String>>): OverrideMap {
            val out = LinkedHashMap<SimSlot, Map<String, FeatureValue>>()
            for ((index, values) in raw) {
                val slot = index.toIntOrNull()?.takeIf { it >= SimSlot.DEVICE.index }?.let { SimSlot(it) } ?: continue
                val parsed = values.mapNotNull { (key, wire) ->
                    val value = FeatureValue.parse(wire)
                    if (value != null && PresetEntry.FEATURE_KEY.matches(key)) key to value else null
                }.toMap()
                if (parsed.isNotEmpty()) out[slot] = parsed
            }
            return ShieldOverrideStore.sanitize(out)
        }
    }
}
