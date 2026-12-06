package dev.nightjar.mast.store.radio

import android.content.Context
import androidx.room.Dao
import androidx.room.Database
import androidx.room.Query
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.sqlite.db.SupportSQLiteDatabase
import androidx.test.core.app.ApplicationProvider
import dev.nightjar.mast.store.events.SimEntity
import dev.nightjar.mast.store.towers.CellDayEntity
import kotlinx.coroutines.flow.map

/**
 * A test database with the radio-history tables and the `sims` table they reference.
 *
 * The real database class lists every table group. This one lets the radio DAOs run alone.
 */
@Database(
    entities = [
        SimEntity::class,
        CellEntity::class,
        CellSightingEntity::class,
        CellDayEntity::class,
        CellSampleEntity::class,
        CellSampleRollupEntity::class,
        NeighbourReportEntity::class,
        SibNeighbourListEntity::class,
        LocationFixEntity::class,
        ModemRateEntity::class,
        ModemRateRollupEntity::class,
        ModemRestartEntity::class,
        MonitoringGapEntity::class,
        NetTypeSpanEntity::class,
        TwoGPresenceEntity::class,
        WifiFamiliarEntity::class,
    ],
    version = 1,
    exportSchema = false,
)
abstract class RadioTestDatabase : RoomDatabase() {
    abstract fun cellDao(): RoomCellDao
    abstract fun sampleDao(): RoomSampleDao
    abstract fun locationDao(): RoomLocationDao
    abstract fun modemHealthDao(): RoomModemHealthDao
    abstract fun twoGPresenceDao(): RoomTwoGPresenceDao
    abstract fun wifiFamiliarDao(): RoomWifiFamiliarDao
    abstract fun readModelQueries(): RadioReadModelQueries
    abstract fun testSims(): TestSimDao

    /** [TableChanges] limited to the tables of this test database. Other tables never emit. It emits once at start. */
    fun testTableChanges(): TableChanges = TableChanges { tables ->
        val known = tables.filter { it in TABLES }
        invalidationTracker.createFlow(*known.toTypedArray(), emitInitialState = true).map { }
    }

    companion object {
        val TABLES: Set<String> = setOf(
            "sims", "cells", "cell_sightings", "cell_days", "cell_samples", "cell_sample_rollups", "neighbour_reports",
            "sib_neighbour_lists", "location_fixes", "modem_rates",
            "modem_rate_rollups", "modem_restarts", "monitoring_gaps", "net_type_spans", "two_g_presence",
            "wifi_familiar",
        )

        /** An in-memory database with foreign keys switched on, as the real store opens it. */
        fun create(): RadioTestDatabase =
            Room.inMemoryDatabaseBuilder(
                ApplicationProvider.getApplicationContext<Context>(),
                RadioTestDatabase::class.java,
            )
                .allowMainThreadQueries()
                .addCallback(
                    object : Callback() {
                        override fun onOpen(db: SupportSQLiteDatabase) {
                            db.execSQL("PRAGMA foreign_keys = ON")
                        }
                    },
                )
                .build()
    }
}

/** Writes `sims` rows with synthetic values. Only the columns the radio tables need are set. */
@Dao
interface TestSimDao {
    @Query(
        "INSERT INTO sims (id, iccid_hash, chip_color, first_seen_ms, last_seen_ms, active) " +
            "VALUES (:id, :iccidHash, 'sim_a', 0, 0, 1)",
    )
    suspend fun insertSim(id: Long, iccidHash: String)
}

/** Inserts synthetic SIMs with these ids. */
suspend fun RadioTestDatabase.insertSims(vararg ids: Long) {
    ids.forEach { testSims().insertSim(it, "test-hash-$it") }
}

/** Synthetic SIM ids used by the tests. */
const val SIM_A: Long = 1
const val SIM_B: Long = 2
