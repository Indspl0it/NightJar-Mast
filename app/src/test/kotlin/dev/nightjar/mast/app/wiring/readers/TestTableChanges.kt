package dev.nightjar.mast.app.wiring.readers

import dev.nightjar.mast.store.radio.TableChanges
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onStart

/**
 * A table change source for tests: [changed] announces a change of the named tables, like the Room
 * invalidation tracker does after a write. Like the real source, each collector gets one item first.
 */
class TestTableChanges : TableChanges {
    private val events = MutableSharedFlow<Set<String>>(extraBufferCapacity = 64)

    /** The tables that a collector asked for, in order. */
    val requested = mutableListOf<Set<String>>()

    override fun observe(tables: Set<String>): Flow<Unit> {
        requested += tables
        return events.filter { changed -> changed.any { it in tables } }.map { }.onStart { emit(Unit) }
    }

    /** Announces that [tables] changed. */
    fun changed(vararg tables: String) {
        events.tryEmit(tables.toSet())
    }
}
