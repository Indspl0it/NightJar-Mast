package dev.nightjar.mast.store.api.fake

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map

/**
 * In-memory stand-in for the encrypted database, shared by the fake DAOs.
 *
 * It behaves like the real store where consumers can see it:
 * - Writes are atomic. A write that breaks a foreign key, primary key or unique constraint throws
 *   [IllegalArgumentException] and changes nothing.
 * - Ids start at 1 and grow. An id of 0 on insert means "assign one".
 * - Deleting a parent row cascades or sets null exactly as the schema says.
 * - Flows emit the current result on collection and again after each write that changes it.
 *
 * Create one per test. Pass the same instance to several fakes so they see the same rows.
 */
class FakeDatabase {
    private val lock = Any()
    private val tables = Tables()
    private val version = MutableStateFlow(0L)

    /** Number of writes so far. Each committed write adds one. */
    val writeCount: Long get() = version.value

    internal fun <T> read(block: Tables.() -> T): T = synchronized(lock) { tables.block() }

    internal fun <T> write(block: Tables.() -> T): T = synchronized(lock) {
        val snapshot = tables.snapshot()
        val result = try {
            tables.block()
        } catch (e: IllegalArgumentException) {
            tables.restore(snapshot)
            throw e
        }
        version.value = version.value + 1
        result
    }

    internal fun <T> observe(query: Tables.() -> T): Flow<T> = version.map { read(query) }.distinctUntilChanged()
}

/** Throws the constraint error the fakes use. */
internal fun constraint(ok: Boolean, message: () -> String) {
    if (!ok) throw IllegalArgumentException("Constraint failed: ${message()}")
}

/** A table whose state can be copied and restored, so a failed write changes nothing. */
internal interface Restorable {
    fun copyState(): Any

    fun restoreState(state: Any)
}

/** A table keyed by a generated `INTEGER PRIMARY KEY`. */
internal class IdTable<T : Any>(
    private val name: String,
    private val idOf: (T) -> Long,
    private val withId: (T, Long) -> T,
) : Restorable {
    private val rows: java.util.TreeMap<Long, T> = java.util.TreeMap()
    private var nextId = 1L

    /** Inserts the row, assigning an id when it is 0. Returns the id. */
    fun insert(row: T): Long {
        val given = idOf(row)
        val id = if (given == 0L) nextId else given
        constraint(id > 0 && !rows.containsKey(id)) { "$name primary key $id exists or is invalid" }
        rows[id] = withId(row, id)
        if (id >= nextId) nextId = id + 1
        return id
    }

    /** Replaces the row with the same id. Returns false when there is no such row. */
    fun replace(row: T): Boolean {
        val id = idOf(row)
        if (!rows.containsKey(id)) return false
        rows[id] = row
        return true
    }

    /** Applies [change] to the row with this id. Returns false when there is no such row. */
    fun update(id: Long, change: (T) -> T): Boolean {
        val row = rows[id] ?: return false
        rows[id] = change(row)
        return true
    }

    /** Applies [change] to every row. */
    fun updateAll(change: (T) -> T) {
        rows.replaceAll { _, row -> change(row) }
    }

    fun delete(id: Long): Boolean = rows.remove(id) != null

    /** Deletes the rows that match and returns their ids. */
    fun deleteWhere(predicate: (T) -> Boolean): List<Long> {
        val ids = rows.filterValues(predicate).keys.toList()
        ids.forEach { rows.remove(it) }
        return ids
    }

    operator fun get(id: Long): T? = rows[id]

    operator fun contains(id: Long): Boolean = rows.containsKey(id)

    /** All rows, ordered by id. */
    fun values(): List<T> = rows.values.toList()

    override fun copyState(): Any = Pair(java.util.TreeMap(rows), nextId)

    override fun restoreState(state: Any) {
        @Suppress("UNCHECKED_CAST")
            val (savedRows, savedNext) = state as Pair<java.util.TreeMap<Long, T>, Long>
        rows.clear()
        rows.putAll(savedRows)
        nextId = savedNext
    }
}

/** A table keyed by a natural or composite key. */
internal class KeyTable<K : Any, T : Any>(private val keyOf: (T) -> K) : Restorable {
    private val rows: LinkedHashMap<K, T> = LinkedHashMap()

    /** Inserts or replaces the row with the same key. */
    fun put(row: T) {
        rows[keyOf(row)] = row
    }

    /** Inserts the row. Returns false and changes nothing when the key exists. */
    fun putIfAbsent(row: T): Boolean = rows.putIfAbsent(keyOf(row), row) == null

    operator fun get(key: K): T? = rows[key]

    operator fun contains(key: K): Boolean = rows.containsKey(key)

    fun delete(key: K): Boolean = rows.remove(key) != null

    fun deleteWhere(predicate: (T) -> Boolean): Int {
        val keys = rows.filterValues(predicate).keys.toList()
        keys.forEach { rows.remove(it) }
        return keys.size
    }

    fun updateAll(change: (T) -> T) {
        rows.replaceAll { _, row -> change(row) }
    }

    /** All rows, in insertion order. */
    fun values(): List<T> = rows.values.toList()

    override fun copyState(): Any = LinkedHashMap(rows)

    override fun restoreState(state: Any) {
        @Suppress("UNCHECKED_CAST")
        val saved = state as LinkedHashMap<K, T>
        rows.clear()
        rows.putAll(saved)
    }
}

/** Returns true when a row from [start] to [end] (null = open) overlaps the half-open range. */
internal fun overlaps(start: Long, end: Long?, fromMs: Long, toMs: Long): Boolean =
    start < toMs && (end == null || end >= fromMs)

/** Returns true when [ts] is in the half-open range. */
internal fun inRange(ts: Long, fromMs: Long, toMs: Long): Boolean = ts in fromMs until toMs
