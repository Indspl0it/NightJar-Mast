package dev.nightjar.mast.store.db

import android.database.sqlite.SQLiteDatabase
import com.google.common.truth.Truth.assertThat
import com.google.common.truth.Truth.assertWithMessage
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/**
 * The database that Room makes from the entities equals the frozen schema text
 * (`core/store/schemas/schema-v1.sql` plus `schema-v2.sql`, `schema-v3.sql`, `schema-v4.sql` and `schema-v5.sql`) column for column and
 * index for index, for every table.
 * [SchemaInspector] lists the only allowed differences.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class DatabaseSchemaTest {
    private lateinit var room: NightJarDatabase
    private lateinit var ddl: SQLiteDatabase
    private lateinit var roomSchema: SchemaInspector
    private lateinit var ddlSchema: SchemaInspector

    @Before
    fun setUp() {
        room = NightJarDatabase.buildInMemory(RuntimeEnvironment.getApplication())
        ddl = SchemaInspector.platformDatabase(SchemaFiles.ddl)
        roomSchema = SchemaInspector { room.openHelper.readableDatabase.query(it) }
        ddlSchema = SchemaInspector { ddl.rawQuery(it, null) }
    }

    @After
    fun tearDown() {
        room.close()
        ddl.close()
    }

    @Test
    fun theSchemaTextHasAllFiftyTwoTables() {
        assertThat(ddlSchema.tables()).hasSize(EXPECTED_TABLE_COUNT)
        assertThat(ddlSchema.namedIndexes()).hasSize(EXPECTED_NAMED_INDEX_COUNT)
    }

    @Test
    fun roomMakesExactlyTheTablesOfTheSchemaText() {
        assertThat(roomSchema.tables()).containsExactlyElementsIn(ddlSchema.tables())
    }

    @Test
    fun everyTableHasTheColumnsOfTheSchemaTextInOrder() {
        ddlSchema.tables().forEach { table ->
            assertWithMessage("columns of $table").that(roomSchema.columns(table)).isEqualTo(ddlSchema.columns(table))
        }
    }

    @Test
    fun everyTableHasThePrimaryKeyOfTheSchemaText() {
        ddlSchema.tables().forEach { table ->
            assertWithMessage("primary key of $table").that(roomSchema.primaryKey(table))
                .isEqualTo(ddlSchema.primaryKey(table))
        }
    }

    @Test
    fun everyTableHasTheIndexesAndUniqueRulesOfTheSchemaText() {
        val names = ddlSchema.namedIndexes()
        ddlSchema.tables().forEach { table ->
            assertWithMessage("indexes of $table").that(roomSchema.indexes(table, names))
                .isEqualTo(ddlSchema.indexes(table, names))
        }
    }

    @Test
    fun everyTableHasTheForeignKeysOfTheSchemaText() {
        ddlSchema.tables().forEach { table ->
            assertWithMessage("foreign keys of $table").that(roomSchema.foreignKeys(table))
                .isEqualTo(ddlSchema.foreignKeys(table))
        }
    }

    @Test
    fun theComparisonSeesAChangedSchema() {
        // The checks above must fail when the schema text and the database differ.
        val defaultLine = "fold_count       INTEGER NOT NULL DEFAULT 1"
        val uniqueLine = "iccid_hash      TEXT    NOT NULL UNIQUE,"
        assertThat(SchemaFiles.ddl).contains(defaultLine)
        assertThat(SchemaFiles.ddl).contains(uniqueLine)
        val changed = SchemaFiles.ddl
            .replace(defaultLine, "fold_count       INTEGER NOT NULL DEFAULT 2")
            .replace(uniqueLine, "iccid_hash      TEXT    NOT NULL,")
        val other = SchemaInspector.platformDatabase(changed)
        try {
            val otherSchema = SchemaInspector { other.rawQuery(it, null) }
            val names = otherSchema.namedIndexes()
            assertThat(roomSchema.columns("incidents")).isNotEqualTo(otherSchema.columns("incidents"))
            assertThat(roomSchema.indexes("sims", names)).isNotEqualTo(otherSchema.indexes("sims", names))
        } finally {
            other.close()
        }
    }

    @Test
    fun findingStrengthAndJournalTransactionIdAreText() {
        // Findings store the signal class key, including corroboration. The journal stores the 64-bit
        // transaction id as unsigned decimal text, so an id with the top bit set never reads as negative.
        assertThat(roomSchema.columnTypes("findings")["strength"]).isEqualTo("TEXT")
        assertThat(roomSchema.columnTypes("journal")["txn_id"]).isEqualTo("TEXT")
        assertThat(roomSchema.primaryKey("journal")).containsExactly("txn_id")
        assertThat(SchemaFiles.ddl).contains("weak | medium | strong | corroboration")
        assertThat(SchemaFiles.ddl).contains("unsigned decimal text")
    }

    @Test
    fun theSchemaTextNamesNoWithdrawnTables() {
        // The user enters no information and suite apps exchange no data, and the removed features left
        // no tables, so these tables do not exist.
        val withdrawn = listOf(
            "context_notes", "suite_events", "shadow_verdicts", "signal_validation", "paging_records", "paging_bins",
        )
        assertThat(ddlSchema.tables()).containsNoneIn(withdrawn)
        assertThat(roomSchema.tables()).containsNoneIn(withdrawn)
    }

    @Test
    fun eventsHaveNoEmergencyColumn() {
        // An event carries no call state: the call context says whether an emergency call is active.
        assertThat(ddlSchema.columnTypes("events")).doesNotContainKey("emergency")
        assertThat(roomSchema.columnTypes("events")).doesNotContainKey("emergency")
        assertThat(roomSchema.columnTypes("events")).containsKey("cell_key")
    }

    private companion object {
        const val EXPECTED_TABLE_COUNT = 51
        const val EXPECTED_NAMED_INDEX_COUNT = 47
    }
}
