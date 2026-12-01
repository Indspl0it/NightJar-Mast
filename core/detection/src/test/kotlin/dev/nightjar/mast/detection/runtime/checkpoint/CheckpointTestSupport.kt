package dev.nightjar.mast.detection.runtime.checkpoint

import dev.nightjar.mast.detection.runtime.exec.MonotonicClock
import dev.nightjar.mast.detection.runtime.exec.WallClock

/** An in-memory [CheckpointStore]. Each failure flag makes the matching call throw. */
internal class InMemoryCheckpointStore : CheckpointStore {
    val rows: MutableMap<Pair<String, Int>, CheckpointRecord> = LinkedHashMap()
    val writes: MutableList<List<CheckpointRecord>> = ArrayList()
    var failWrite: Boolean = false
    var failRead: Boolean = false
    var failDelete: Boolean = false

    override suspend fun write(records: List<CheckpointRecord>) {
        if (failWrite) throw IllegalStateException("write failed")
        writes += records
        for (record in records) rows[record.analyzerId to record.simIndex] = record
    }

    override suspend fun read(simIndex: Int): List<CheckpointRecord> {
        if (failRead) throw IllegalStateException("read failed")
        return rows.values.filter { it.simIndex == simIndex }
    }

    override suspend fun delete(analyzerId: String, simIndex: Int) {
        if (failDelete) throw IllegalStateException("delete failed")
        rows.remove(analyzerId to simIndex)
    }
}

/** An in-memory [HistoryStore]. Each failure flag makes the matching call throw. */
internal class InMemoryHistoryStore : HistoryStore {
    val rows: MutableMap<Pair<String, Int>, HistoryRecord> = LinkedHashMap()
    val writes: MutableList<List<HistoryRecord>> = ArrayList()
    var failWrite: Boolean = false
    var failRead: Boolean = false

    override suspend fun write(records: List<HistoryRecord>) {
        if (failWrite) throw IllegalStateException("write failed")
        writes += records
        for (record in records) rows[record.analyzerId to record.simIndex] = record
    }

    override suspend fun read(simIndex: Int): List<HistoryRecord> {
        if (failRead) throw IllegalStateException("read failed")
        return rows.values.filter { it.simIndex == simIndex }
    }

    override suspend fun delete(analyzerId: String, simIndex: Int) {
        rows.remove(analyzerId to simIndex)
    }
}

/** Both clocks, set by hand. They move together through [advance]. */
internal class TestClocks(var elapsedNs: Long = START_ELAPSED_NS, var wallMs: Long = START_WALL_MS) {
    val elapsed: MonotonicClock = MonotonicClock { elapsedNs }
    val wall: WallClock = WallClock { wallMs }

    fun advance(ns: Long) {
        elapsedNs += ns
        wallMs += ns / NS_PER_MS
    }

    companion object {
        const val START_ELAPSED_NS: Long = 3_600_000_000_000L
        const val START_WALL_MS: Long = 1_700_000_000_000L
    }
}

internal const val NS_PER_MS: Long = 1_000_000L
internal const val NS_PER_SECOND: Long = 1_000_000_000L
