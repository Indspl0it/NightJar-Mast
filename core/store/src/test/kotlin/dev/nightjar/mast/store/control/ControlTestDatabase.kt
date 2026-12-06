package dev.nightjar.mast.store.control

import androidx.room.Database
import androidx.room.Room
import androidx.room.RoomDatabase
import dev.nightjar.mast.store.events.SimEntity
import org.robolectric.RuntimeEnvironment

/**
 * A test-only database with the control-state tables and `sims`, the parent of `baselines`.
 *
 * The app database lists every table. These tests need only the control tables, so they run
 * without the other table groups.
 */
@Database(
    entities = [
        SimEntity::class,
        BaselineEntity::class,
        AnalyzerStateEntity::class,
        AnalyzerHistoryEntity::class,
        PolicyStateEntity::class,
        PolicyOverrideEntity::class,
        PolicyTriggerEntity::class,
        DesiredStateEntity::class,
        JournalEntity::class,
        BackupEntity::class,
        AreaLearningEntity::class,
        BaselineHeldEntity::class,
    ],
    version = 1,
    exportSchema = false,
)
abstract class ControlTestDatabase : RoomDatabase() {
    abstract fun baselineDao(): RoomBaselineDao
    abstract fun analyzerStateDao(): RoomAnalyzerStateDao
    abstract fun analyzerHistoryDao(): RoomAnalyzerHistoryDao
    abstract fun policyDao(): RoomPolicyDao
    abstract fun journalDao(): RoomJournalDao
    abstract fun backupDao(): RoomBackupDao
    abstract fun areaLearningDao(): RoomAreaLearningDao
    abstract fun baselineHeldDao(): RoomBaselineHeldDao

    /** Adds a `sims` row with a synthetic hash, so rows that reference the SIM can be inserted. */
    fun insertSim(id: Long) {
        openHelper.writableDatabase.execSQL(
            "INSERT INTO sims (id, iccid_hash, chip_color, first_seen_ms, last_seen_ms, active) " +
                "VALUES ($id, 'hash-$id', 'sim_a', 0, 0, 1)",
        )
    }

    companion object {
        /** An in-memory database. Room turns on foreign keys because the entities declare them. */
        fun create(): ControlTestDatabase =
            Room.inMemoryDatabaseBuilder(RuntimeEnvironment.getApplication(), ControlTestDatabase::class.java)
                .allowMainThreadQueries()
                .build()
    }
}
