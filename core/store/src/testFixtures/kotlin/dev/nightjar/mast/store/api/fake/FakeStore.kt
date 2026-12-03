package dev.nightjar.mast.store.api.fake

import kotlinx.coroutines.CoroutineScope

/**
 * Every store fake over one shared [FakeDatabase], so a row written through one DAO is visible to
 * the others and to the read models. Use it when a test touches more than one DAO.
 */
class FakeStore(
    val db: FakeDatabase = FakeDatabase(),
    clock: () -> Long = { 0L },
    writerScope: CoroutineScope? = null,
) {
    val eventDao = FakeEventDao(db)
    val rawDao = FakeRawDao(db)
    val pinDao = FakePinDao(db)
    val incidentDao = FakeIncidentDao(db)
    val findingDao = FakeFindingDao(db)
    val cellDao = FakeCellDao(db)
    val sampleDao = FakeSampleDao(db)
    val locationDao = FakeLocationDao(db)
    val modemHealthDao = FakeModemHealthDao(db)
    val twoGPresenceDao = FakeTwoGPresenceDao(db)
    val wifiFamiliarDao = FakeWifiFamiliarDao(db)
    val towerDao = FakeTowerDao(db)
    val dataPackDao = FakeDataPackDao(db)
    val mapRegionDao = FakeMapRegionDao(db)
    val downloadLogDao = FakeDownloadLogDao(db)
    val baselineDao = FakeBaselineDao(db)
    val analyzerStateDao = FakeAnalyzerStateDao(db)
    val analyzerHistoryDao = FakeAnalyzerHistoryDao(db)
    val policyDao = FakePolicyDao(db)
    val journalDao = FakeJournalDao(db)
    val backupDao = FakeBackupDao(db)
    val notificationLogDao = FakeNotificationLogDao(db)
    val muteDao = FakeMuteDao(db)
    val exportLogDao = FakeExportLogDao(db)
    val replayDao = FakeReplayDao(db)
    val corpusDao = FakeCorpusDao(db)
    val researchAuditDao = FakeResearchAuditDao(db)
    val cellHistoryDao = FakeCellHistoryDao(db)
    val timelineDao = FakeTimelineDao(db)
    val arrivalStore = FakeArrivalStore()

    val batchingWriter = FakeBatchingWriter(db, scope = writerScope)
    val pinRepository = FakePinRepository(pinDao, clock)
    val encryptedFiles = FakeEncryptedFiles()
    val identifierHasher = FakeIdentifierHasher()
    val storeHealth = FakeStoreHealth()
}
