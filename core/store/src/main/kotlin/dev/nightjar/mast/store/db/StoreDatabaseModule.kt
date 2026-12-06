package dev.nightjar.mast.store.db

import android.content.Context
import dagger.Binds
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.android.qualifiers.ApplicationContext
import dagger.hilt.components.SingletonComponent
import dev.nightjar.mast.store.api.AnalyzerHistoryDao
import dev.nightjar.mast.store.api.AnalyzerStateDao
import dev.nightjar.mast.store.api.BackupDao
import dev.nightjar.mast.store.api.AreaLearningDao
import dev.nightjar.mast.store.api.BaselineBinDao
import dev.nightjar.mast.store.api.BaselineHeldDao
import dev.nightjar.mast.store.api.BaselineDao
import dev.nightjar.mast.store.api.CellDao
import dev.nightjar.mast.store.api.CellHistoryDao
import dev.nightjar.mast.store.api.CorpusDao
import dev.nightjar.mast.store.api.DataPackDao
import dev.nightjar.mast.store.api.DownloadLogDao
import dev.nightjar.mast.store.api.EventDao
import dev.nightjar.mast.store.api.ExportLogDao
import dev.nightjar.mast.store.api.FindingDao
import dev.nightjar.mast.store.api.IncidentDao
import dev.nightjar.mast.store.api.JournalDao
import dev.nightjar.mast.store.api.LocationDao
import dev.nightjar.mast.store.api.MapRegionDao
import dev.nightjar.mast.store.api.ModemHealthDao
import dev.nightjar.mast.store.api.MuteDao
import dev.nightjar.mast.store.api.NotificationLogDao
import dev.nightjar.mast.store.api.PinDao
import dev.nightjar.mast.store.api.PinRepository
import dev.nightjar.mast.store.api.PolicyDao
import dev.nightjar.mast.store.api.RawDao
import dev.nightjar.mast.store.api.ReplayDao
import dev.nightjar.mast.store.api.ResearchAuditDao
import dev.nightjar.mast.store.api.SampleDao
import dev.nightjar.mast.store.api.StoreHealth
import dev.nightjar.mast.store.api.TimelineDao
import dev.nightjar.mast.store.api.TowerDao
import dev.nightjar.mast.store.api.TwoGPresenceDao
import dev.nightjar.mast.store.api.WifiFamiliarDao
import dev.nightjar.mast.store.crypto.DatabaseEncryption
import dev.nightjar.mast.store.crypto.DatabaseModeGuard
import dev.nightjar.mast.store.crypto.PlainOpenHelperFactory
import dev.nightjar.mast.store.crypto.SqlCipherOpenHelperFactory
import dev.nightjar.mast.store.crypto.StoreHealthSink
import dev.nightjar.mast.store.crypto.StoreKeys
import dev.nightjar.mast.store.radio.RoomCellHistoryDao
import dev.nightjar.mast.store.radio.RoomTimelineDao
import dev.nightjar.mast.store.radio.tableChanges
import dev.nightjar.mast.store.recovery.PreOpenRotation
import javax.inject.Provider
import javax.inject.Singleton

/**
 * Provides the store database, every public DAO, the pin repository and the store health.
 *
 * - The database opens through the [SqlCipherOpenHelperFactory] that the crypto module provides, or,
 *   when the build turns encryption off ([DatabaseEncryption], a debug build only), through the
 *   [PlainOpenHelperFactory]. This module does not make a second SQLCipher factory.
 * - [StoreHealthMonitor] is both the [StoreHealthSink] the crypto layer reports to and the
 *   [StoreHealth] the app reads, so a report shows at once.
 * - Room makes each DAO once per database, so the DAO providers are not scoped.
 */
@Module
@InstallIn(SingletonComponent::class)
abstract class StoreDatabaseModule {

    @Binds
    abstract fun storeHealth(monitor: StoreHealthMonitor): StoreHealth

    @Binds
    abstract fun storeHealthSink(monitor: StoreHealthMonitor): StoreHealthSink

    companion object {

        /**
         * Builds the database. A recovery that an earlier process deferred first moves the corrupt
         * file aside ([PreOpenRotation]): nothing holds the file open yet, so the first reader
         * opens a fresh database and the store start task salvages the moved file into it. The
         * step is a few file renames and never throws.
         */
        @Provides
        @Singleton
        fun database(
            @ApplicationContext context: Context,
            encryption: DatabaseEncryption,
            cipherFactory: Provider<SqlCipherOpenHelperFactory>,
            health: StoreHealthSink,
        ): NightJarDatabase {
            val file = context.getDatabasePath(StoreKeys.DATABASE_NAME)
            PreOpenRotation(file).run()
            // A file of the other mode (a debug build with a plain database next to an encrypted file,
            // or the reverse) moves aside, so the open never meets the wrong mode.
            DatabaseModeGuard(file, encryption.enabled).run()
            val factory = if (encryption.enabled) cipherFactory.get() else PlainOpenHelperFactory(health)
            return NightJarDatabase.build(context, factory)
        }

        // core, events and raw evidence
        @Provides fun eventDao(db: NightJarDatabase): EventDao = db.eventDao()

        @Provides fun rawDao(db: NightJarDatabase): RawDao = db.rawDao()

        @Provides fun pinDao(db: NightJarDatabase): PinDao = db.pinDao()

        // incidents and findings
        @Provides fun incidentDao(db: NightJarDatabase): IncidentDao = db.incidentDao()

        @Provides fun findingDao(db: NightJarDatabase): FindingDao = db.findingDao()

        // radio history
        @Provides fun cellDao(db: NightJarDatabase): CellDao = db.cellDao()

        @Provides fun sampleDao(db: NightJarDatabase): SampleDao = db.sampleDao()

        @Provides fun locationDao(db: NightJarDatabase): LocationDao = db.locationDao()

        @Provides fun modemHealthDao(db: NightJarDatabase): ModemHealthDao = db.modemHealthDao()

        @Provides fun twoGPresenceDao(db: NightJarDatabase): TwoGPresenceDao = db.twoGPresenceDao()

        @Provides fun wifiFamiliarDao(db: NightJarDatabase): WifiFamiliarDao = db.wifiFamiliarDao()

        // public data
        @Provides fun towerDao(db: NightJarDatabase): TowerDao = db.towerDao()

        @Provides fun dataPackDao(db: NightJarDatabase): DataPackDao = db.dataPackDao()
        @Provides fun mapRegionDao(db: NightJarDatabase): MapRegionDao = db.mapRegionDao()

        @Provides fun downloadLogDao(db: NightJarDatabase): DownloadLogDao = db.downloadLogDao()

        // control state
        @Provides fun baselineDao(db: NightJarDatabase): BaselineDao = db.baselineDao()

        @Provides fun baselineBinDao(db: NightJarDatabase): BaselineBinDao = db.baselineDao()

        @Provides fun areaLearningDao(db: NightJarDatabase): AreaLearningDao = db.areaLearningDao()

        @Provides fun baselineHeldDao(db: NightJarDatabase): BaselineHeldDao = db.baselineHeldDao()

        @Provides fun analyzerStateDao(db: NightJarDatabase): AnalyzerStateDao = db.analyzerStateDao()
        @Provides fun analyzerHistoryDao(db: NightJarDatabase): AnalyzerHistoryDao = db.analyzerHistoryDao()

        @Provides fun policyDao(db: NightJarDatabase): PolicyDao = db.policyDao()

        @Provides fun journalDao(db: NightJarDatabase): JournalDao = db.journalDao()

        @Provides fun backupDao(db: NightJarDatabase): BackupDao = db.backupDao()

        // activity logs
        @Provides fun notificationLogDao(db: NightJarDatabase): NotificationLogDao = db.notificationLogDao()

        @Provides fun muteDao(db: NightJarDatabase): MuteDao = db.muteDao()

        @Provides fun exportLogDao(db: NightJarDatabase): ExportLogDao = db.exportLogDao()

        @Provides fun replayDao(db: NightJarDatabase): ReplayDao = db.replayDao()

        @Provides fun corpusDao(db: NightJarDatabase): CorpusDao = db.corpusDao()

        @Provides fun researchAuditDao(db: NightJarDatabase): ResearchAuditDao = db.researchAuditDao()

        // services
        @Provides
        @Singleton
        fun pinRepository(db: NightJarDatabase): PinRepository =
            RoomPinRepository(db.pinDao(), System::currentTimeMillis)

        // read models that combine several table groups
        @Provides
        @Singleton
        fun cellHistoryDao(db: NightJarDatabase): CellHistoryDao =
            RoomCellHistoryDao(db.cellDao(), db.incidentDao(), db.towerDao(), db.tableChanges())

        @Provides
        @Singleton
        fun timelineDao(db: NightJarDatabase): TimelineDao = RoomTimelineDao(
            samples = db.sampleDao(),
            modemHealth = db.modemHealthDao(),
            incidents = db.incidentDao(),
            queries = db.radioReadModelQueries(),
            changes = db.tableChanges(),
        )
    }
}
