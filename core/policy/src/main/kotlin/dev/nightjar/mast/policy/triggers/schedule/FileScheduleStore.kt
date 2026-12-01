package dev.nightjar.mast.policy.triggers.schedule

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
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.time.DayOfWeek
import java.time.LocalTime

/**
 * One schedule as it is stored.
 *
 * @property days ISO day numbers, 1 (Monday) to 7 (Sunday).
 * @property start the start as minutes after midnight, 0 to 1439.
 * @property end the end as minutes after midnight, 0 to 1439.
 * @property level the level key of a level target, or null for a shield set.
 * @property values the values of a shield set. Empty for a level target.
 */
@Serializable
data class StoredSchedule(
    @SerialName("id") val id: String,
    @SerialName("days") val days: List<Int>,
    @SerialName("start") val start: Int,
    @SerialName("end") val end: Int,
    @SerialName("level") val level: String? = null,
    @SerialName("values") val values: Map<String, PresetValue> = emptyMap(),
    @SerialName("enabled") val enabled: Boolean = true,
) {
    /** The schedule, or null when the record is not valid. */
    fun toSchedule(): Schedule? {
        if (days.any { it !in 1..DAYS_PER_WEEK } || start !in MINUTES || end !in MINUTES) return null
        val target = when {
            level != null && values.isEmpty() -> Level.fromKey(level)?.let { ScheduleTarget.ToLevel(it) }
            level == null && values.isNotEmpty() -> try {
                ScheduleTarget.ToValues(values)
            } catch (e: IllegalArgumentException) {
                null
            }
            else -> null
        } ?: return null
        return try {
            Schedule(
                id = id,
                days = days.map { DayOfWeek.of(it) }.toSet(),
                start = LocalTime.of(start / MINUTES_PER_HOUR, start % MINUTES_PER_HOUR),
                end = LocalTime.of(end / MINUTES_PER_HOUR, end % MINUTES_PER_HOUR),
                target = target,
                enabled = enabled,
            )
        } catch (e: IllegalArgumentException) {
            null
        }
    }

    companion object {
        private const val DAYS_PER_WEEK = 7
        private const val MINUTES_PER_HOUR = 60
        private val MINUTES = 0 until 24 * MINUTES_PER_HOUR

        /** The record of [schedule]. */
        fun of(schedule: Schedule): StoredSchedule = StoredSchedule(
            id = schedule.id,
            days = schedule.days.map { it.value }.sorted(),
            start = schedule.start.hour * MINUTES_PER_HOUR + schedule.start.minute,
            end = schedule.end.hour * MINUTES_PER_HOUR + schedule.end.minute,
            level = (schedule.target as? ScheduleTarget.ToLevel)?.level?.key,
            values = (schedule.target as? ScheduleTarget.ToValues)?.values.orEmpty(),
            enabled = schedule.enabled,
        )
    }
}

/**
 * The schedules of the user in a JSON file in the app's private files folder.
 *
 * A write goes to a temporary file first and then replaces the file, so a crash leaves the old list
 * or the new one. A missing file, a file larger than [MAX_FILE_BYTES] or a file that is not valid
 * reads as no schedules. A record that is not valid is skipped. At most [Schedule.MAX_SCHEDULES]
 * schedules are kept, with distinct IDs.
 *
 * @param file the schedule file.
 * @param io the dispatcher for file access. The app injects its IO dispatcher.
 */
class FileScheduleStore(
    private val file: File,
    private val io: CoroutineDispatcher,
) : ScheduleSource {
    private val mutex = Mutex()
    private val state = MutableStateFlow<List<Schedule>?>(null)

    override val schedules: Flow<List<Schedule>> = flow {
        mutex.withLock { if (state.value == null) state.value = read() }
        emitAll(state.filterNotNull())
    }

    /**
     * Adds [schedule], or replaces the schedule with the same ID. Returns false, and changes
     * nothing, when the list is full.
     *
     * @throws IOException when the file cannot be written. The list then stays as it was.
     */
    suspend fun put(schedule: Schedule): Boolean = change { list ->
        val index = list.indexOfFirst { it.id == schedule.id }
        when {
            index >= 0 -> list.toMutableList().also { it[index] = schedule }
            list.size >= Schedule.MAX_SCHEDULES -> null
            else -> list + schedule
        }
    }

    /**
     * Removes the schedule with [id]. Returns false when there is none.
     *
     * @throws IOException when the file cannot be written. The list then stays as it was.
     */
    suspend fun remove(id: String): Boolean = change { list ->
        list.filterNot { it.id == id }.takeIf { it.size != list.size }
    }

    private suspend fun change(mutation: (List<Schedule>) -> List<Schedule>?): Boolean = mutex.withLock {
        val current = state.value ?: read()
        val next = mutation(current)
        if (next == null) {
            state.value = current
            return@withLock false
        }
        write(next)
        state.value = next
        true
    }

    private suspend fun read(): List<Schedule> = withContext(io) {
        try {
            if (!file.isFile) return@withContext emptyList()
            if (file.length() > MAX_FILE_BYTES) {
                NjLog.w(TAG, "The schedule file is too large and is ignored.")
                return@withContext emptyList()
            }
            val records = JSON.decodeFromString(LIST, file.readText(Charsets.UTF_8))
            val schedules = records.mapNotNull { it.toSchedule() }.distinctBy { it.id }.take(Schedule.MAX_SCHEDULES)
            if (schedules.size != records.size) NjLog.w(TAG, "Some schedule records are not valid and are skipped.")
            schedules
        } catch (e: IOException) {
            NjLog.w(TAG, "The schedule file cannot be read.", e)
            emptyList()
        } catch (e: SerializationException) {
            NjLog.w(TAG, "The schedule file is not valid and is ignored.", e)
            emptyList()
        } catch (e: IllegalArgumentException) {
            NjLog.w(TAG, "The schedule file is not valid and is ignored.", e)
            emptyList()
        }
    }

    private suspend fun write(schedules: List<Schedule>) {
        withContext(io) {
            val folder = file.absoluteFile.parentFile ?: throw IOException("The schedule file has no folder.")
            if (!folder.isDirectory && !folder.mkdirs()) throw IOException("The schedule folder cannot be made.")
            val temp = File(folder, file.name + TEMP_SUFFIX)
            temp.writeText(JSON.encodeToString(LIST, schedules.map { StoredSchedule.of(it) }), Charsets.UTF_8)
            // File.renameTo does not replace an existing file on every platform. Files.move does.
            try {
                Files.move(temp.toPath(), file.toPath(), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
            } catch (e: IOException) {
                temp.delete()
                throw IOException("The schedule file cannot be replaced.", e)
            }
        }
    }

    companion object {
        /** The largest schedule file that is read. */
        const val MAX_FILE_BYTES: Long = 64 * 1024

        private const val TEMP_SUFFIX: String = ".tmp"
        private const val TAG: String = "FileScheduleStore"
        private val LIST = ListSerializer(StoredSchedule.serializer())
        private val JSON = Json { ignoreUnknownKeys = true }
    }
}
