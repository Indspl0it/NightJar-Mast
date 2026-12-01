package dev.nightjar.mast.store.repo

import androidx.room.RoomDatabase
import androidx.room.withTransaction
import dev.nightjar.mast.core.api.store.AnalyzerCheckpoint
import dev.nightjar.mast.core.api.store.AnalyzerStateStore
import dev.nightjar.mast.dal.api.plugin.SimSlot
import dev.nightjar.mast.store.api.AnalyzerStateDao
import dev.nightjar.mast.store.api.AnalyzerStateRow
import dev.nightjar.mast.store.api.Blob
import dev.nightjar.mast.store.db.NightJarDatabase
import javax.inject.Inject
import javax.inject.Singleton

/**
 * The analyzer checkpoints over the `analyzer_state` table of the encrypted store.
 *
 * The `sim_id` column holds the slot index; [SimSlot.DEVICE] is -1, the value for an analyzer that
 * does not depend on one SIM.
 *
 * Versions: the table keeps one checkpoint per analyzer and slot. A [put] of a new analyzer version
 * replaces the checkpoint of the earlier version, because a new version cannot read the state of an
 * earlier one. [get] of a version that is not the stored one gives null, so the analyzer starts
 * fresh.
 *
 * A row with no last sequence number reads as no checkpoint: the analyzer cannot know which events
 * the state holds, so it starts fresh and never skips events.
 *
 * Durability: a checkpoint survives a process restart after [put] returns, because the row is
 * committed before it returns.
 */
@Singleton
class RoomAnalyzerStateStore internal constructor(
    private val db: RoomDatabase,
    private val states: AnalyzerStateDao,
) : AnalyzerStateStore {
    @Inject
    constructor(db: NightJarDatabase) : this(db, db.analyzerStateDao())

    override suspend fun get(analyzerId: String, analyzerVersion: Int, sim: SimSlot): AnalyzerCheckpoint? {
        val row = states.get(analyzerId, sim.index.toLong()) ?: return null
        if (row.analyzerVersion != analyzerVersion) return null
        val lastSeq = row.lastSeq ?: return null
        return AnalyzerCheckpoint(
            analyzerId = row.analyzerId,
            analyzerVersion = row.analyzerVersion,
            sim = sim,
            state = row.state.toByteArray(),
            lastSeq = lastSeq,
            savedMs = row.checkpointMs,
        )
    }

    override suspend fun put(checkpoint: AnalyzerCheckpoint) {
        states.upsert(
            AnalyzerStateRow(
                analyzerId = checkpoint.analyzerId,
                simId = checkpoint.sim.index.toLong(),
                analyzerVersion = checkpoint.analyzerVersion,
                state = Blob.of(checkpoint.state),
                lastSeq = checkpoint.lastSeq,
                checkpointMs = checkpoint.savedMs,
            ),
        )
    }

    override suspend fun delete(analyzerId: String): Int = db.withTransaction {
        states.forAnalyzer(analyzerId).count { states.delete(it.analyzerId, it.simId) }
    }
}
