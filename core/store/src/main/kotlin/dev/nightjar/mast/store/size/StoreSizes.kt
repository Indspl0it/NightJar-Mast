package dev.nightjar.mast.store.size

/**
 * The size of the recorder tables, and a trim of their oldest rows for the recorder's storage budget.
 *
 * The bytes of a row are the stored length of all its columns. This is the data the rows hold, not
 * the pages of the database file, so the numbers are the same on every phone and every page size.
 */
interface StoreSizes {
    /**
     * The use of [tables] together, pinned rows included.
     *
     * @throws IllegalArgumentException when a table is not a recorder table (see [RecorderTables]).
     */
    suspend fun usage(tables: List<String>): TableUsage

    /**
     * Emits once after the observer of [tables] is registered, then when rows of [tables] were
     * written or deleted. Cold. The first item is the signal for the read at start: a write after
     * it never goes unseen. The default never emits, for a store that cannot tell.
     *
     * @throws IllegalArgumentException when a table is not a recorder table.
     */
    fun changes(tables: List<String>): kotlinx.coroutines.flow.Flow<Unit> = kotlinx.coroutines.flow.emptyFlow()

    /** The use of every recorder table, and the total. */
    suspend fun report(): StoreSizeReport

    /**
     * Deletes the oldest rows of [tables] until at least [bytesToFree] bytes are free, or no row
     * that may be deleted is left. Returns the bytes freed.
     *
     * Order: the tables of the lowest priority go first (samples first, events last, see
     * [RecorderTables.priority]); inside one priority, the oldest row of those tables goes first.
     *
     * Kept: rows inside a pin, events pinned to an incident or used as evidence of any incident,
     * rows that belong to an incident, rows whose cell an incident names, rows after the start of an
     * open incident and rows inside a retention hold.
     *
     * @throws IllegalArgumentException when a table is not a recorder table.
     */
    suspend fun trimOldestUnpinned(tables: List<String>, bytesToFree: Long): Long

    /**
     * The bytes of the pinned data, which the trim never deletes: the rows of the recorder tables
     * that a pin covers or that belong to an incident, the events pinned to an incident, and every
     * raw frame (raw frames are kept only for incident snapshots).
     *
     * @throws IllegalStateException when the database has no such table.
     */
    suspend fun pinnedBytes(): Long
}

/**
 * The use of some tables.
 *
 * @property bytes the bytes that the rows hold.
 * @property oldestMs the time of the oldest row, or null when the tables are empty.
 */
data class TableUsage(val bytes: Long, val oldestMs: Long?)

/**
 * The use of every recorder table.
 *
 * @property tables the use per table, in [RecorderTables.ALL] order.
 */
data class StoreSizeReport(val tables: Map<String, TableUsage>) {
    /** The bytes of all recorder tables together. */
    val totalBytes: Long
        get() = tables.values.fold(0L) { sum, usage -> sum.saturatingPlus(usage.bytes) }
}

/**
 * The recorder tables that [StoreSizes] measures and trims, with their time column and trim
 * priority. Only these names go into SQL.
 */
object RecorderTables {
    /** Trim priority: a lower value is trimmed first. */
    enum class Priority {
        /** High-rate measurements: serving cell samples and modem message rates. */
        SAMPLE,

        /** Neighbour reports and broadcast neighbour lists. */
        NEIGHBOUR,

        /** Location fixes and network type spans. */
        LOCATION,

        /** Rollups, which keep a summary of trimmed raw rows. */
        ROLLUP,

        /** Events, the evidence that analyzers read. */
        EVENT,
    }

    /** One recorder table. */
    data class Table(val name: String, val timeColumn: String, val priority: Priority)

    /** Every recorder table, in trim order. */
    val ALL: List<Table> = listOf(
        Table("cell_samples", "ts_ms", Priority.SAMPLE),
        Table("modem_rates", "ts_ms", Priority.SAMPLE),
        Table("neighbour_reports", "ts_ms", Priority.NEIGHBOUR),
        Table("sib_neighbour_lists", "ts_ms", Priority.NEIGHBOUR),
        Table("location_fixes", "ts_ms", Priority.LOCATION),
        Table("net_type_spans", "start_ms", Priority.LOCATION),
        Table("cell_sample_rollups", "minute_ms", Priority.ROLLUP),
        Table("modem_rate_rollups", "minute_ms", Priority.ROLLUP),
        Table("events", "ts_ms", Priority.EVENT),
    )

    private val BY_NAME: Map<String, Table> = ALL.associateBy { it.name }

    /** The table named [name], or null when it is not a recorder table. */
    fun byName(name: String): Table? = BY_NAME[name]

    /**
     * The tables named [names], each once, in [ALL] order.
     *
     * @throws IllegalArgumentException when a name is not a recorder table.
     */
    fun resolve(names: List<String>): List<Table> {
        val unknown = names.filter { it !in BY_NAME }
        require(unknown.isEmpty()) { "Not a recorder table: $unknown" }
        val wanted = names.toSet()
        return ALL.filter { it.name in wanted }
    }
}

internal fun Long.saturatingPlus(other: Long): Long {
    val sum = this + other
    // Overflow happens only when both have the same sign and the sum has the other sign.
    return if (((this xor sum) and (other xor sum)) < 0) {
        if (this < 0) Long.MIN_VALUE else Long.MAX_VALUE
    } else {
        sum
    }
}
