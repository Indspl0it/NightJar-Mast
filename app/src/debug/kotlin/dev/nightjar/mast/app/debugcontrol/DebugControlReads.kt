package dev.nightjar.mast.app.debugcontrol

import dev.nightjar.mast.detection.runtime.exec.SimLaneStats
import dev.nightjar.mast.store.api.EventRow
import nightjar.contract.v1.NormalizedEvent

/** Pure reads of the debug control, so unit tests check them without a device. */
internal object DebugControlReads {

    /** The most event types that [eventCounts] lists. */
    const val MAX_LISTED_TYPES: Int = 16

    /** The row count and the first [MAX_LISTED_TYPES] event types of [rows], lowest type first. */
    fun eventCounts(rows: List<EventRow>, limitReached: Boolean): Map<String, Any?> = mapOf(
        "total" to rows.size,
        "types" to rows.map { it.type }.distinct().sorted().take(MAX_LISTED_TYPES),
        "limitReached" to limitReached,
    )

    /** The lane counters, only for [analyzerId] when it is not null. */
    fun lanesJson(lanes: Map<Int, SimLaneStats>, analyzerId: String?): List<Map<String, Any?>> =
        lanes.toSortedMap().values.map { lane ->
            mapOf(
                "sim" to lane.sim,
                "laneDropResets" to lane.laneDropResets,
                "analyzers" to lane.analyzers.filter { analyzerId == null || it.id == analyzerId }.map { run ->
                    mapOf(
                        "id" to run.id,
                        "mode" to run.mode.name,
                        "steps" to run.steps,
                        "overruns" to run.overruns,
                        "failures" to run.failures,
                        "throttledQueued" to run.throttledQueued,
                        "throttledDropped" to run.throttledDropped,
                        "skippedNoContext" to run.skippedNoContext,
                    )
                },
            )
        }
}

/**
 * A health note of an analyzer, as the scheduler put it on the bus.
 *
 * @property atWallMs When the note was seen, in UTC epoch milliseconds.
 */
internal data class HealthNote(
    val component: String,
    val componentId: String,
    val state: String,
    val detail: String,
    val atWallMs: Long,
) {
    fun toJson(): Map<String, Any?> = mapOf(
        "component" to component,
        "componentId" to componentId,
        "state" to state,
        "detail" to detail,
        "atWallMs" to atWallMs,
    )

    companion object {
        /** The note in [event], or null when the event is not a health event. */
        fun of(event: NormalizedEvent, atWallMs: Long): HealthNote? {
            val health = event.pipeline_health ?: return null
            return HealthNote(
                component = health.component.name,
                componentId = health.component_id.take(MAX_ID_CHARS),
                state = health.state.name,
                detail = health.detail_code.take(MAX_ID_CHARS),
                atWallMs = atWallMs,
            )
        }

        private const val MAX_ID_CHARS = 64
    }
}

/** The latest [capacity] health notes. Thread safe. */
internal class HealthNotes(private val capacity: Int = DEFAULT_CAPACITY) {
    init {
        require(capacity in 1..MAX_CAPACITY) { "The capacity must be 1 to $MAX_CAPACITY" }
    }

    private val notes = ArrayDeque<HealthNote>()
    private var seen = 0L

    fun add(note: HealthNote) {
        synchronized(notes) {
            if (notes.size == capacity) notes.removeFirst()
            notes.addLast(note)
            seen++
        }
    }

    fun clear() {
        synchronized(notes) {
            notes.clear()
            seen = 0L
        }
    }

    /** The kept notes, oldest first, and how many were seen since the last [clear]. */
    fun snapshot(): Pair<List<HealthNote>, Long> = synchronized(notes) { notes.toList() to seen }

    companion object {
        const val DEFAULT_CAPACITY: Int = 64
        const val MAX_CAPACITY: Int = 1_024
    }
}
