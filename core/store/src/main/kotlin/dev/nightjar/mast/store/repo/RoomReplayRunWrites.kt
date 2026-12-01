package dev.nightjar.mast.store.repo

import androidx.room.RoomDatabase
import androidx.room.withTransaction
import dagger.Binds
import dagger.Module
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import dev.nightjar.mast.store.api.FindingDao
import dev.nightjar.mast.store.api.FindingRow
import dev.nightjar.mast.store.api.ReplayDao
import dev.nightjar.mast.store.api.ReplayRunRow
import dev.nightjar.mast.store.api.ReplayRunWrite
import dev.nightjar.mast.store.api.ReplayRunWrites
import dev.nightjar.mast.store.db.NightJarDatabase
import javax.inject.Inject
import javax.inject.Singleton

/**
 * [ReplayRunWrites] over the `replay_runs` and `findings` tables. Each write runs in one Room
 * transaction: the stored state is read, checked and replaced (with the findings) or nothing is
 * written. A replay finding never points to an incident.
 */
@Singleton
class RoomReplayRunWrites internal constructor(
    private val db: RoomDatabase,
    private val runs: ReplayDao,
    private val findings: FindingDao,
) : ReplayRunWrites {
    @Inject
    constructor(db: NightJarDatabase) : this(db, db.replayDao(), db.findingDao())

    override suspend fun replaceIf(row: ReplayRunRow, expected: Set<String>): ReplayRunWrite =
        db.withTransaction {
            val check = check(row.id, expected)
            if (check != ReplayRunWrite.Done) return@withTransaction check
            if (runs.updateRun(row)) ReplayRunWrite.Done else ReplayRunWrite.Missing
        }

    override suspend fun commitSegment(row: ReplayRunRow, findings: List<FindingRow>, expected: Set<String>): ReplayRunWrite =
        db.withTransaction {
            val check = check(row.id, expected)
            if (check != ReplayRunWrite.Done) return@withTransaction check
            for (finding in findings) {
                this.findings.insertFinding(finding.copy(id = 0, incidentId = null, replayRunId = row.id))
            }
            if (runs.updateRun(row)) ReplayRunWrite.Done else ReplayRunWrite.Missing
        }

    private suspend fun check(id: Long, expected: Set<String>): ReplayRunWrite {
        val stored = runs.run(id) ?: return ReplayRunWrite.Missing
        return if (stored.state in expected) ReplayRunWrite.Done else ReplayRunWrite.Conflict(stored.state)
    }
}

/** Binds the replay run writes of the store. */
@Module
@InstallIn(SingletonComponent::class)
abstract class ReplayRunWritesModule {
    @Binds
    abstract fun replayRunWrites(writes: RoomReplayRunWrites): ReplayRunWrites
}
