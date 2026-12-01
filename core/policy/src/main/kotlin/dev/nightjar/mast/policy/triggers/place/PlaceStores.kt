package dev.nightjar.mast.policy.triggers.place

import dev.nightjar.mast.core.api.feature.PresetValue
import dev.nightjar.mast.core.api.model.policy.Level
import dev.nightjar.mast.core.api.security.NjLog
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.KSerializer
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.StandardCopyOption

/** The saved places. The app binds it to [FilePlaceStore]. */
interface PlaceSource {
    /** The current places. It emits again after each change. */
    val places: Flow<List<Place>>
}

/**
 * One place as it is stored.
 *
 * @property level the level key of a level target, or null for a shield set.
 * @property values the values of a shield set. Empty for a level target.
 * @property city true for a place that city search added.
 * @property outline the corners of an outline as a flat list: latitude, longitude, latitude, longitude
 *   and so on. Null for a circle. Files from before outlines existed have no such key.
 * @property name the name that the user typed, or null. Files from before names existed have no
 *   such key and read as null. A name that is not valid (blank or too long) is cleaned on read, so
 *   the place itself is never lost because of its name.
 */
@Serializable
data class StoredPlace(
    @SerialName("id") val id: String,
    @SerialName("lat") val lat: Double,
    @SerialName("lon") val lon: Double,
    @SerialName("radius_m") val radiusM: Double = Place.DEFAULT_RADIUS_M,
    @SerialName("level") val level: String? = null,
    @SerialName("values") val values: Map<String, PresetValue> = emptyMap(),
    @SerialName("enabled") val enabled: Boolean = true,
    @SerialName("name") val name: String? = null,
    @SerialName("outline") val outline: List<Double>? = null,
    @SerialName("city") val city: Boolean = false,
) {
    /** The place, or null when the record is not valid. */
    fun toPlace(): Place? = try {
        val target = when {
            level != null && values.isEmpty() -> Level.fromKey(level)?.let { PlaceTarget.ToLevel(it) }
            level == null && values.isNotEmpty() -> PlaceTarget.ToValues(values)
            else -> null
        }
        val ring = outline?.let { flat ->
            if (flat.size % 2 != 0) return@let null
            List(flat.size / 2) { GeoPoint(flat[2 * it], flat[2 * it + 1]) }
        }
        // A stored outline that is not valid does not lose the place: it stays as a circle.
        target?.let { Place(id, lat, lon, radiusM, it, enabled, Place.cleanName(name), ring?.takeIf(Outline::isValid), city) }
    } catch (e: IllegalArgumentException) {
        null
    }

    companion object {
        /** The record of [place]. */
        fun of(place: Place): StoredPlace = StoredPlace(
            id = place.id,
            lat = place.lat,
            lon = place.lon,
            radiusM = place.radiusM,
            level = (place.target as? PlaceTarget.ToLevel)?.level?.key,
            values = (place.target as? PlaceTarget.ToValues)?.values.orEmpty(),
            enabled = place.enabled,
            name = place.name,
            outline = place.outline?.flatMap { listOf(it.lat, it.lon) },
            city = place.city,
        )
    }
}

/**
 * A small JSON file in the app's private files folder. A write goes to a temporary file first and
 * then replaces the file, so a crash leaves the old content or the new one. A missing file, a file
 * larger than [maxBytes] or a file that is not valid reads as null.
 */
internal class JsonFile<T>(
    private val file: File,
    private val serializer: KSerializer<T>,
    private val maxBytes: Long,
    private val tag: String,
) {
    fun read(): T? = try {
        when {
            !file.isFile -> null
            file.length() > maxBytes -> {
                NjLog.w(tag, "The file is too large and is ignored.")
                null
            }
            else -> JSON.decodeFromString(serializer, file.readText(Charsets.UTF_8))
        }
    } catch (e: IOException) {
        NjLog.w(tag, "The file cannot be read.", e)
        null
    } catch (e: SerializationException) {
        NjLog.w(tag, "The file is not valid and is ignored.", e)
        null
    } catch (e: IllegalArgumentException) {
        NjLog.w(tag, "The file is not valid and is ignored.", e)
        null
    }

    fun write(value: T) {
        val folder = file.absoluteFile.parentFile ?: throw IOException("The file has no folder.")
        if (!folder.isDirectory && !folder.mkdirs()) throw IOException("The folder cannot be made.")
        val temp = File(folder, file.name + ".tmp")
        temp.writeText(JSON.encodeToString(serializer, value), Charsets.UTF_8)
        // File.renameTo does not replace an existing file on every platform. Files.move does.
        try {
            Files.move(temp.toPath(), file.toPath(), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
        } catch (e: IOException) {
            temp.delete()
            throw IOException("The file cannot be replaced.", e)
        }
    }

    private companion object {
        val JSON = Json { ignoreUnknownKeys = true }
    }
}

/**
 * The saved places in a JSON file in the app's private files folder. The file never leaves the
 * phone. A record that is not valid is skipped. At most [Place.MAX_PLACES] places are kept, with
 * distinct IDs.
 *
 * @param io the dispatcher for file access. The app injects its IO dispatcher.
 */
class FilePlaceStore(file: File, private val io: CoroutineDispatcher) : PlaceSource {
    private val json = JsonFile(file, ListSerializer(StoredPlace.serializer()), MAX_FILE_BYTES, TAG)
    private val mutex = Mutex()
    private val state = MutableStateFlow<List<Place>?>(null)

    override val places: Flow<List<Place>> = flow {
        mutex.withLock { if (state.value == null) state.value = read() }
        emitAll(state.filterNotNull())
    }

    /**
     * Adds [place], or replaces the place with the same ID. Returns false, and changes nothing, when
     * the list is full.
     *
     * @throws IOException when the file cannot be written. The list then stays as it was.
     */
    suspend fun put(place: Place): Boolean = change { list ->
        val index = list.indexOfFirst { it.id == place.id }
        when {
            index >= 0 -> list.toMutableList().also { it[index] = place }
            list.size >= Place.MAX_PLACES -> null
            else -> list + place
        }
    }

    /**
     * Adds a new place under the first free ID `place-<n>`. [build] makes the place for that ID.
     * The ID is picked and the place saved under the store lock, so two screens that add a place at
     * the same time never get the same ID and never replace each other's place.
     *
     * Returns the ID, or null, and changes nothing, when the list is full.
     *
     * @throws IOException when the file cannot be written. The list then stays as it was.
     */
    suspend fun addWithFreeId(build: (id: String) -> Place): String? {
        var added: String? = null
        change { list ->
            val taken = list.mapTo(HashSet()) { it.id }
            if (list.size >= Place.MAX_PLACES) return@change null
            val id = (1..Place.MAX_PLACES).map { "${Place.ID_PREFIX}$it" }.firstOrNull { it !in taken }
                ?: return@change null
            val place = build(id)
            require(place.id == id) { "The new place must use the ID that the store gave." }
            added = id
            list + place
        }
        return added
    }

    /**
     * Removes the place with [id]. Returns false when there is none.
     *
     * @throws IOException when the file cannot be written. The list then stays as it was.
     */
    suspend fun remove(id: String): Boolean = change { list ->
        list.filterNot { it.id == id }.takeIf { it.size != list.size }
    }

    private suspend fun change(mutation: (List<Place>) -> List<Place>?): Boolean = mutex.withLock {
        val current = state.value ?: read()
        val next = mutation(current)
        if (next == null) {
            state.value = current
            return@withLock false
        }
        withContext(io) { json.write(next.map { StoredPlace.of(it) }) }
        state.value = next
        true
    }

    private suspend fun read(): List<Place> = withContext(io) {
        val records = json.read() ?: return@withContext emptyList()
        val places = records.mapNotNull { it.toPlace() }.distinctBy { it.id }.take(Place.MAX_PLACES)
        if (places.size != records.size) NjLog.w(TAG, "Some place records are not valid and are skipped.")
        places
    }

    companion object {
        /** The largest place file that is read. */
        const val MAX_FILE_BYTES: Long = 2L * 1024 * 1024

        private const val TAG: String = "FilePlaceStore"
    }
}
