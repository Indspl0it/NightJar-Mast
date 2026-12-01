package dev.nightjar.mast.alerts.mute

import dev.nightjar.mast.dal.api.plugin.SimSlot
import kotlinx.coroutines.flow.Flow

/**
 * Where the mute rows live: the `mutes` table of the store.
 *
 * Core modules never depend on each other, so the app wires this port to the store mute table.
 * The port only adds rows and sets the unmute time. It has no delete, because a mute never
 * removes data.
 *
 * Calls can throw [java.io.IOException] or any database exception. [MuteRepository] handles them.
 */
interface MuteLog {
    /** Adds [record] (its [MuteRecord.id] is ignored) and returns the new row ID. */
    suspend fun insert(record: MuteRecord): Long

    /** Sets the unmute time of row [id]. Returns false when no such row exists. */
    suspend fun unmute(id: Long, unmutedMs: Long): Boolean

    /** Every row, newest first. */
    fun observeAll(): Flow<List<MuteRecord>>
}

/**
 * One `mutes` row.
 *
 * @property id The row ID. Zero before the insert.
 * @property signalId A verdict-model signal key or an incident type key.
 * @property sim The SIM slot, or null for all SIM slots and the device.
 * @property mutedMs The start, in milliseconds since the Unix epoch.
 * @property untilMs The planned end, or null for "until unmuted".
 * @property source Where the mute came from.
 * @property unmutedMs When the user removed the mute, or null.
 */
data class MuteRecord(
    val id: Long = 0L,
    val signalId: String,
    val sim: SimSlot?,
    val mutedMs: Long,
    val untilMs: Long?,
    val source: MuteSource,
    val unmutedMs: Long? = null,
) {
    /** True when the mute is in force at [nowMs]. */
    fun activeAt(nowMs: Long): Boolean =
        unmutedMs == null && mutedMs <= nowMs && (untilMs == null || nowMs < untilMs)
}

/**
 * Where a mute came from.
 *
 * @property key The stable key in the `mutes.source` column.
 */
enum class MuteSource(val key: String) {
    /** The user muted the signal from an incident. */
    INCIDENT("incident"),

    /** The user muted the signal in Settings. */
    SETTINGS("settings"),

    /** The user accepted a mute suggestion. */
    SUGGESTION("suggestion"),
    ;

    companion object {
        /** Returns the source for [key], or null when no source has that key. */
        fun fromKey(key: String): MuteSource? = entries.firstOrNull { it.key == key }
    }
}

/** How long a mute lasts. */
enum class MuteDuration(val millis: Long?) {
    /** One day. */
    ONE_DAY(24L * 60L * 60L * 1_000L),

    /** Seven days. */
    SEVEN_DAYS(7L * 24L * 60L * 60L * 1_000L),

    /** Until the user removes the mute. */
    UNTIL_UNMUTED(null),
}
