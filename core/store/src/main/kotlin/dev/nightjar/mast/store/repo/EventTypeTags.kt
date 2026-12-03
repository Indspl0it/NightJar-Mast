package dev.nightjar.mast.store.repo

import dev.nightjar.mast.core.api.event.EventType
import dev.nightjar.mast.store.api.Blob
import dev.nightjar.mast.store.api.EventRow

/**
 * The `type` column values (body field numbers) of each [EventType], so that a query can filter
 * by type in SQL and use the index on SIM, type and time.
 *
 * The map comes from the contract itself: each body field number is decoded with an empty body,
 * and [EventType.of] names the type of the result. A new body field in the contract needs no
 * change here.
 */
internal object EventTypeTags {
    private val byType: Map<EventType, List<Int>> by lazy {
        EventRowCodec.BODY_FIELDS
            .mapNotNull { tag -> EventRowCodec.decode(emptyBody(tag), sim = -1)?.let { EventType.of(it) }?.let { it to tag } }
            .groupBy({ it.first }, { it.second })
    }

    /** The field numbers of [types], ascending. Empty when no type of [types] has a body field. */
    fun tagsOf(types: Set<EventType>): List<Int> = types.flatMap { byType[it].orEmpty() }.distinct().sorted()

    private fun emptyBody(tag: Int) = EventRow(
        bootId = "",
        source = 0,
        seq = 0L,
        tsElapsedNs = 0L,
        tsMs = 0L,
        simId = null,
        confidence = 0,
        backend = "",
        type = tag,
        schemaVersion = 0,
        payload = Blob.EMPTY,
        rawRefs = null,
        qdbRef = null,
        cellKey = null,
    )
}
