package dev.nightjar.mast.store.db

import android.database.sqlite.SQLiteConstraintException
import androidx.sqlite.db.SupportSQLiteDatabase
import androidx.sqlite.db.SupportSQLiteOpenHelper
import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.store.api.NetTypeSpanRow
import dev.nightjar.mast.store.api.SchemaMetaRow
import dev.nightjar.mast.store.api.SimRow
import dev.nightjar.mast.store.crypto.StoreKeys
import kotlinx.coroutines.test.runTest
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class NightJarDatabaseTest {
    private val context = RuntimeEnvironment.getApplication()

    @Test
    fun theStoreDatabaseUsesTheSharedFileNameAndTheGivenOpenHelperFactory() {
        // The crypto layer checks for this file name before it makes a new key, so the names must agree.
        val factory = RecordingFactory()
        val db = NightJarDatabase.build(context, factory)
        try {
            db.openHelper
            val configuration = assertNotNull(factory.configuration, "Room used the given factory")
            assertEquals(StoreKeys.DATABASE_NAME, configuration.name)
            assertEquals("nightjar.db", configuration.name)
            assertEquals(NightJarDatabase.VERSION, configuration.callback.version)
            assertEquals(true, factory.helper?.writeAheadLogging, "write-ahead logging requested")
        } finally {
            db.close()
        }
    }

    @Test
    fun aNewDatabaseRecordsTheSchemaVersionAndCreationTime() = runTest {
        val db = NightJarDatabase.buildInMemory(context, nowMs = { 1_234L })
        try {
            val events = StoreDatabaseModule.eventDao(db)
            assertEquals(NightJarDatabase.VERSION.toString(), events.meta(SchemaMetaRow.KEY_SCHEMA_VERSION))
            assertEquals("1234", events.meta(SchemaMetaRow.KEY_CREATED_MS))
            assertNull(events.meta(SchemaMetaRow.KEY_LAST_VACUUM_MS))
        } finally {
            db.close()
        }
    }

    @Test
    fun theCreationTimeIsNeverReplaced() = runTest {
        val db = NightJarDatabase.buildInMemory(context, nowMs = { 1_234L })
        try {
            val events = StoreDatabaseModule.eventDao(db)
            assertEquals("1234", events.meta(SchemaMetaRow.KEY_CREATED_MS))
            SchemaMetaCallback { 9_999L }.onCreate(db.openHelper.writableDatabase)
            assertEquals("1234", events.meta(SchemaMetaRow.KEY_CREATED_MS))
            assertEquals(NightJarDatabase.VERSION.toString(), events.meta(SchemaMetaRow.KEY_SCHEMA_VERSION))
        } finally {
            db.close()
        }
    }

    @Test
    fun aClockBeforeTheEpochIsStoredAsZero() = runTest {
        val db = NightJarDatabase.buildInMemory(context, nowMs = { -5L })
        try {
            assertEquals("0", StoreDatabaseModule.eventDao(db).meta(SchemaMetaRow.KEY_CREATED_MS))
        } finally {
            db.close()
        }
    }

    @Test
    fun foreignKeysAreEnforced() {
        val db = NightJarDatabase.buildInMemory(context)
        try {
            assertFailsWith<SQLiteConstraintException> {
                db.openHelper.writableDatabase.execSQL(
                    "INSERT INTO pins (from_ms, to_ms, sim_id, reason, created_ms) VALUES (1, 2, 999, 'user', 3)",
                )
            }
        } finally {
            db.close()
        }
    }

    @Test
    fun theModuleProvidesEveryPublicDao() {
        val db = NightJarDatabase.buildInMemory(context)
        try {
            val daos = with(StoreDatabaseModule) {
                listOf(
                    eventDao(db), rawDao(db), pinDao(db), incidentDao(db), findingDao(db),
                    cellDao(db), sampleDao(db), locationDao(db),
                    modemHealthDao(db), twoGPresenceDao(db), wifiFamiliarDao(db), towerDao(db), dataPackDao(db),
                    downloadLogDao(db), baselineDao(db), analyzerStateDao(db), policyDao(db), journalDao(db),
                    backupDao(db), notificationLogDao(db), muteDao(db), exportLogDao(db), replayDao(db),
                    corpusDao(db), researchAuditDao(db), cellHistoryDao(db), timelineDao(db),
                )
            }
            // One provider per public DAO interface of the store API.
            assertThat(daos).hasSize(PUBLIC_DAO_COUNT)
            assertThat(daos.map { it.javaClass }.toSet()).hasSize(PUBLIC_DAO_COUNT)
        } finally {
            db.close()
        }
    }

    @Test
    fun theReadModelsReadAcrossTableGroups() = runTest {
        val db = NightJarDatabase.buildInMemory(context)
        try {
            val simId = StoreDatabaseModule.eventDao(db).upsertSim(
                SimRow(iccidHash = "hash-1", chipColor = "sim_a", firstSeenMs = 1, lastSeenMs = 2),
            )
            StoreDatabaseModule.sampleDao(db).insertSpan(
                NetTypeSpanRow(
                    simId = simId,
                    startMs = 1_000,
                    endMs = 2_000,
                    netType = "lte",
                    cellKey = "lte:001-01:1:256",
                ),
            )

            val window = StoreDatabaseModule.timelineDao(db).window(0, 10_000)
            assertThat(window.spans.keys).containsExactly(simId)
            assertThat(window.spans.getValue(simId).single().netType).isEqualTo("lte")
            assertThat(window.incidents).isEmpty()

            assertNull(StoreDatabaseModule.cellHistoryDao(db).history("lte:001-01:1:256", 0, 10_000))
        } finally {
            db.close()
        }
    }

    /** Records the configuration Room passes and returns a helper that never opens a file. */
    private class RecordingFactory : SupportSQLiteOpenHelper.Factory {
        var configuration: SupportSQLiteOpenHelper.Configuration? = null
        var helper: StubHelper? = null

        override fun create(configuration: SupportSQLiteOpenHelper.Configuration): SupportSQLiteOpenHelper {
            this.configuration = configuration
            return StubHelper(configuration.name).also { helper = it }
        }
    }

    private class StubHelper(override val databaseName: String?) : SupportSQLiteOpenHelper {
        var writeAheadLogging: Boolean? = null

        override fun setWriteAheadLoggingEnabled(enabled: Boolean) {
            writeAheadLogging = enabled
        }

        override val writableDatabase: SupportSQLiteDatabase
            get() = throw UnsupportedOperationException("The stub helper opens no database")

        override val readableDatabase: SupportSQLiteDatabase
            get() = throw UnsupportedOperationException("The stub helper opens no database")

        override fun close() = Unit
    }

    private companion object {
        const val PUBLIC_DAO_COUNT = 27
    }
}
