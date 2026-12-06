package dev.nightjar.mast.store.db

import android.content.Context
import androidx.room.Database
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.sqlite.db.SupportSQLiteDatabase
import androidx.sqlite.db.SupportSQLiteOpenHelper
import dev.nightjar.mast.store.activity.CorpusResultEntity
import dev.nightjar.mast.store.activity.CorpusTraceEntity
import dev.nightjar.mast.store.activity.ExportEntity
import dev.nightjar.mast.store.activity.MuteEntity
import dev.nightjar.mast.store.activity.NotificationEntity
import dev.nightjar.mast.store.activity.ReplayRunEntity
import dev.nightjar.mast.store.activity.ResearchAuditEntity
import dev.nightjar.mast.store.activity.RoomCorpusDao
import dev.nightjar.mast.store.activity.RoomExportLogDao
import dev.nightjar.mast.store.activity.RoomMuteDao
import dev.nightjar.mast.store.activity.RoomNotificationLogDao
import dev.nightjar.mast.store.activity.RoomReplayDao
import dev.nightjar.mast.store.activity.RoomResearchAuditDao
import dev.nightjar.mast.store.activity.WipeLogEntity
import dev.nightjar.mast.store.api.SchemaMetaRow
import dev.nightjar.mast.store.control.AnalyzerHistoryEntity
import dev.nightjar.mast.store.control.AnalyzerStateEntity
import dev.nightjar.mast.store.control.AreaLearningEntity
import dev.nightjar.mast.store.control.BackupEntity
import dev.nightjar.mast.store.control.BaselineEntity
import dev.nightjar.mast.store.control.BaselineHeldEntity
import dev.nightjar.mast.store.control.DesiredStateEntity
import dev.nightjar.mast.store.control.JournalEntity
import dev.nightjar.mast.store.control.PolicyOverrideEntity
import dev.nightjar.mast.store.control.PolicyStateEntity
import dev.nightjar.mast.store.control.PolicyTriggerEntity
import dev.nightjar.mast.store.control.RoomAnalyzerHistoryDao
import dev.nightjar.mast.store.control.RoomAnalyzerStateDao
import dev.nightjar.mast.store.control.RoomAreaLearningDao
import dev.nightjar.mast.store.control.RoomBackupDao
import dev.nightjar.mast.store.control.RoomBaselineDao
import dev.nightjar.mast.store.control.RoomBaselineHeldDao
import dev.nightjar.mast.store.control.RoomJournalDao
import dev.nightjar.mast.store.control.RoomPolicyDao
import dev.nightjar.mast.store.crypto.StoreKeys
import dev.nightjar.mast.store.events.EventEntity
import dev.nightjar.mast.store.events.PinEntity
import dev.nightjar.mast.store.events.PinnedEventEntity
import dev.nightjar.mast.store.events.RawFrameEntity
import dev.nightjar.mast.store.events.RawSliceEntity
import dev.nightjar.mast.store.events.RoomEventDao
import dev.nightjar.mast.store.events.RoomPinDao
import dev.nightjar.mast.store.events.RoomRawDao
import dev.nightjar.mast.store.events.SchemaMetaEntity
import dev.nightjar.mast.store.events.SimEntity
import dev.nightjar.mast.store.incidents.FindingEntity
import dev.nightjar.mast.store.incidents.FindingEvidenceEntity
import dev.nightjar.mast.store.incidents.IncidentActionEntity
import dev.nightjar.mast.store.incidents.IncidentCellEntity
import dev.nightjar.mast.store.incidents.IncidentEntity
import dev.nightjar.mast.store.incidents.IncidentGateEntity
import dev.nightjar.mast.store.incidents.IncidentSimEntity
import dev.nightjar.mast.store.incidents.IncidentTimelineDao
import dev.nightjar.mast.store.incidents.InfoDailyCountEntity
import dev.nightjar.mast.store.incidents.RoomFindingDao
import dev.nightjar.mast.store.incidents.RoomIncidentDao
import dev.nightjar.mast.store.incidents.RoomInfoDailyCountDao
import dev.nightjar.mast.store.publicdata.DataPackEntity
import dev.nightjar.mast.store.publicdata.DownloadEntity
import dev.nightjar.mast.store.publicdata.MapRegionEntity
import dev.nightjar.mast.store.publicdata.RoomDataPackDao
import dev.nightjar.mast.store.publicdata.RoomDownloadLogDao
import dev.nightjar.mast.store.publicdata.RoomMapRegionDao
import dev.nightjar.mast.store.publicdata.RoomTowerDao
import dev.nightjar.mast.store.publicdata.TileBoxEntity
import dev.nightjar.mast.store.publicdata.TowerEntity
import dev.nightjar.mast.store.publicdata.TowerPackEntity
import dev.nightjar.mast.store.radio.CellEntity
import dev.nightjar.mast.store.radio.CellSampleEntity
import dev.nightjar.mast.store.radio.CellSampleRollupEntity
import dev.nightjar.mast.store.radio.CellSightingEntity
import dev.nightjar.mast.store.radio.LocationFixEntity
import dev.nightjar.mast.store.radio.ModemRateEntity
import dev.nightjar.mast.store.radio.ModemRateRollupEntity
import dev.nightjar.mast.store.radio.ModemRestartEntity
import dev.nightjar.mast.store.radio.MonitoringGapEntity
import dev.nightjar.mast.store.radio.NeighbourReportEntity
import dev.nightjar.mast.store.radio.NetTypeSpanEntity
import dev.nightjar.mast.store.radio.RadioReadModelQueries
import dev.nightjar.mast.store.radio.RoomCellDao
import dev.nightjar.mast.store.radio.RoomLocationDao
import dev.nightjar.mast.store.radio.RoomModemHealthDao
import dev.nightjar.mast.store.radio.RoomSampleDao
import dev.nightjar.mast.store.radio.RoomTwoGPresenceDao
import dev.nightjar.mast.store.radio.RoomWifiFamiliarDao
import dev.nightjar.mast.store.radio.SibNeighbourListEntity
import dev.nightjar.mast.store.radio.TwoGPresenceEntity
import dev.nightjar.mast.store.radio.WifiFamiliarEntity
import dev.nightjar.mast.store.travel.ArrivalEntity
import dev.nightjar.mast.store.towers.CellDayEntity
import dev.nightjar.mast.store.towers.RoomTowerStateDao
import dev.nightjar.mast.store.towers.TowerStateEntity
import dev.nightjar.mast.store.travel.RoomArrivalDao

/**
 * The one NightJar database: every table of schema version 1, encrypted with SQLCipher.
 *
 * - Entities are listed in the order of the schema text (`core/store/schemas/schema-v1.sql`), so the
 *   exported schema JSON reads in the same order.
 * - The schema grows only by a new version with a migration (see [StoreMigrations]). There is no destructive
 *   fallback: an open that needs a missing migration fails and the store reports its health,
 *   but no row is ever dropped.
 * - Build it only with [build], so that every open (app and tests) uses the same configuration.
 * - Downgrade (an older app opens a file that a newer app upgraded) is refused: Room finds no
 *   migration and the open fails, the store health reports it, and no row is dropped. A user gets
 *   there only by installing an older APK over a newer one. It never falls back to a destructive
 *   downgrade.
 */
@Database(
    entities = [
        // core and raw evidence (the events table is at the end of the list)
        SchemaMetaEntity::class,
        SimEntity::class,
        RawFrameEntity::class,
        RawSliceEntity::class,
        PinEntity::class,
        PinnedEventEntity::class,
        // incidents and findings (the incident and finding tables are at the end of the list)
        IncidentSimEntity::class,
        IncidentCellEntity::class,
        IncidentGateEntity::class,
        IncidentActionEntity::class,
        FindingEvidenceEntity::class,
        // radio history
        CellEntity::class,
        CellSightingEntity::class,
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
        // public data
        TowerPackEntity::class,
        TowerEntity::class,
        DataPackEntity::class,
        TileBoxEntity::class,
        DownloadEntity::class,
        // control state
        BaselineEntity::class,
        AnalyzerStateEntity::class,
        PolicyStateEntity::class,
        PolicyOverrideEntity::class,
        PolicyTriggerEntity::class,
        DesiredStateEntity::class,
        JournalEntity::class,
        BackupEntity::class,
        // activity logs
        NotificationEntity::class,
        MuteEntity::class,
        ExportEntity::class,
        ReplayRunEntity::class,
        CorpusTraceEntity::class,
        CorpusResultEntity::class,
        ResearchAuditEntity::class,
        WipeLogEntity::class,
        // travel (schema version 2)
        ArrivalEntity::class,
        // The migration to version 3 copies these two tables, so the schema text lists them last.
        IncidentEntity::class,
        FindingEntity::class,
        // schema-v4.sql copies the events table (the migration itself drops the column in place),
        // so the schema text lists it last.
        EventEntity::class,
        // analyzer history (schema version 5)
        AnalyzerHistoryEntity::class,
        // map region files (schema version 6)
        MapRegionEntity::class,
        // daily counts of aged-out Info incidents (schema version 7)
        InfoDailyCountEntity::class,
        // area learning and held baseline samples (schema version 8)
        AreaLearningEntity::class,
        BaselineHeldEntity::class,
        // known towers (schema version 9)
        CellDayEntity::class,
        TowerStateEntity::class,
    ],
    version = NightJarDatabase.VERSION,
    exportSchema = true,
)
abstract class NightJarDatabase : RoomDatabase() {

    // core, events and raw evidence
    abstract fun eventDao(): RoomEventDao
    abstract fun rawDao(): RoomRawDao
    abstract fun pinDao(): RoomPinDao

    // incidents and findings
    abstract fun incidentDao(): RoomIncidentDao
    abstract fun findingDao(): RoomFindingDao
    abstract fun incidentTimelineDao(): IncidentTimelineDao
    abstract fun infoDailyCountDao(): RoomInfoDailyCountDao

    // radio history
    abstract fun cellDao(): RoomCellDao
    abstract fun sampleDao(): RoomSampleDao
    abstract fun locationDao(): RoomLocationDao
    abstract fun modemHealthDao(): RoomModemHealthDao
    abstract fun twoGPresenceDao(): RoomTwoGPresenceDao
    abstract fun wifiFamiliarDao(): RoomWifiFamiliarDao
    abstract fun radioReadModelQueries(): RadioReadModelQueries

    // public data
    abstract fun towerDao(): RoomTowerDao
    abstract fun dataPackDao(): RoomDataPackDao
    abstract fun mapRegionDao(): RoomMapRegionDao
    abstract fun downloadLogDao(): RoomDownloadLogDao

    // control state
    abstract fun baselineDao(): RoomBaselineDao
    abstract fun analyzerStateDao(): RoomAnalyzerStateDao
    abstract fun analyzerHistoryDao(): RoomAnalyzerHistoryDao
    abstract fun areaLearningDao(): RoomAreaLearningDao
    abstract fun baselineHeldDao(): RoomBaselineHeldDao
    abstract fun policyDao(): RoomPolicyDao
    abstract fun journalDao(): RoomJournalDao
    abstract fun backupDao(): RoomBackupDao

    // activity logs
    abstract fun notificationLogDao(): RoomNotificationLogDao
    abstract fun muteDao(): RoomMuteDao
    abstract fun exportLogDao(): RoomExportLogDao
    abstract fun replayDao(): RoomReplayDao
    abstract fun corpusDao(): RoomCorpusDao
    abstract fun researchAuditDao(): RoomResearchAuditDao

    // travel (schema version 2)
    abstract fun arrivalDao(): RoomArrivalDao

    // known towers (schema version 9)
    abstract fun towerStateDao(): RoomTowerStateDao

    companion object {
        /**
         * Schema version. Version 1 is the frozen schema text (`schema-v1.sql`). Version 2 adds the
         * `arrival_entries` table (`schema-v2.sql`); [StoreMigrations] moves a version 1 file to it.
         * Version 3 removes the shadow-mode tables and columns and the paging tables
         * (`schema-v3.sql`); [StoreMigrations] moves a version 2 file to it. Version 4 removes the
         * `emergency` column of `events` (`schema-v4.sql`); [StoreMigrations] moves a version 3 file
         * to it. Version 5 adds the `analyzer_history` table (`schema-v5.sql`); [StoreMigrations]
         * moves a version 4 file to it and changes no row. Version 6 adds the `map_regions` table
         * (`schema-v6.sql`); [StoreMigrations] moves a version 5 file to it and changes no row.
         * Version 7 adds the `info_daily_counts` table (`schema-v7.sql`); [StoreMigrations] moves a
         * version 6 file to it and gives each Info incident its real incident type.
         * Version 9 adds the `cell_days` and `tower_states` tables (`schema-v9.sql`); [StoreMigrations]
         * moves a version 8 file to it and fills `cell_days` from the stored sightings.
         */
        const val VERSION: Int = 9

        /**
         * Builds the store database in the app database folder under [StoreKeys.DATABASE_NAME].
         *
         * [openHelperFactory] is the SQLCipher factory from the crypto module in the app. It sets
         * the raw key, write-ahead logging and the connection settings, and reports open failures
         * to the store health. [nowMs] gives the creation time written to `schema_meta`.
         */
        fun build(
            context: Context,
            openHelperFactory: SupportSQLiteOpenHelper.Factory,
            nowMs: () -> Long = System::currentTimeMillis,
        ): NightJarDatabase = configure(
            Room.databaseBuilder(context.applicationContext, NightJarDatabase::class.java, StoreKeys.DATABASE_NAME),
            openHelperFactory,
            nowMs,
        ).build()

        /**
         * Same configuration as [build], for a database that lives only in memory (tests). A null
         * [openHelperFactory] uses the platform SQLite without encryption.
         */
        internal fun buildInMemory(
            context: Context,
            openHelperFactory: SupportSQLiteOpenHelper.Factory? = null,
            nowMs: () -> Long = System::currentTimeMillis,
        ): NightJarDatabase = configure(
            Room.inMemoryDatabaseBuilder(context.applicationContext, NightJarDatabase::class.java),
            openHelperFactory,
            nowMs,
        ).build()

        private fun configure(
            builder: RoomDatabase.Builder<NightJarDatabase>,
            factory: SupportSQLiteOpenHelper.Factory?,
            nowMs: () -> Long,
        ): RoomDatabase.Builder<NightJarDatabase> {
            if (factory != null) builder.openHelperFactory(factory)
            return builder
                .addMigrations(*StoreMigrations.ALL)
                .setJournalMode(RoomDatabase.JournalMode.WRITE_AHEAD_LOGGING)
                .addCallback(SchemaMetaCallback(nowMs))
                .addCallback(WalSyncCallback())
        }
    }
}

/**
 * Sets `PRAGMA synchronous=NORMAL` each time the database opens. With the write-ahead log, a commit
 * then does not wait for a disk sync: the log is synced at checkpoints. A crash of the app loses
 * nothing that is committed. A power loss or an OS crash can lose the last commits, but never
 * corrupts the file. The recorder writes many small transactions, so this saves many disk syncs
 * and battery. The setting is per connection, so it is set at each open.
 */
internal class WalSyncCallback : RoomDatabase.Callback() {
    override fun onOpen(db: SupportSQLiteDatabase) {
        db.execSQL("PRAGMA synchronous=NORMAL")
    }
}

/**
 * Writes the store-wide `schema_meta` rows when the database file is first made: the schema version
 * and the creation time. `INSERT OR IGNORE` keeps rows that are already there, so the callback
 * never changes the creation time of an existing store.
 *
 * A clock that returns a negative time (a wrong system clock) is stored as 0, the earliest valid
 * epoch time, so readers never parse a negative creation time.
 */
internal class SchemaMetaCallback(private val nowMs: () -> Long) : RoomDatabase.Callback() {

    override fun onCreate(db: SupportSQLiteDatabase) {
        val created = nowMs().coerceAtLeast(0L)
        db.execSQL(
            "INSERT OR IGNORE INTO schema_meta (`key`, value) VALUES (?, ?)",
            arrayOf<Any?>(SchemaMetaRow.KEY_SCHEMA_VERSION, NightJarDatabase.VERSION.toString()),
        )
        db.execSQL(
            "INSERT OR IGNORE INTO schema_meta (`key`, value) VALUES (?, ?)",
            arrayOf<Any?>(SchemaMetaRow.KEY_CREATED_MS, created.toString()),
        )
    }
}
