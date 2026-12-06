package dev.nightjar.mast.store.db

import android.database.sqlite.SQLiteDatabase
import com.google.common.truth.Truth.assertThat
import com.google.common.truth.Truth.assertWithMessage
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/**
 * The exported Room schema JSON checked into `core/store/schemas/` equals the frozen schema text.
 *
 * Room writes the JSON again on each build when the entities change. These tests fail when the
 * checked-in JSON and the schema text differ, and when the JSON is older than the entities.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class ExportedSchemaTest {
    private lateinit var ddl: SQLiteDatabase
    private lateinit var ddlSchema: SchemaInspector
    private lateinit var database: JSONObject
    private lateinit var entities: List<JSONObject>

    @Before
    fun setUp() {
        ddl = SchemaInspector.platformDatabase(SchemaFiles.ddl)
        ddlSchema = SchemaInspector { ddl.rawQuery(it, null) }
        val root = JSONObject(SchemaFiles.exportedJson)
        assertThat(root.getInt("formatVersion")).isEqualTo(1)
        database = root.getJSONObject("database")
        entities = database.getJSONArray("entities").objects()
    }

    @After
    fun tearDown() = ddl.close()

    @Test
    fun theExportIsTheCurrentSchemaVersion() {
        assertThat(database.getInt("version")).isEqualTo(NightJarDatabase.VERSION)
    }

    @Test
    fun theExportListsTheTablesOfTheSchemaTextInOrder() {
        assertThat(entities.map { it.getString("tableName") }).containsExactlyElementsIn(ddlSchema.tables()).inOrder()
    }

    @Test
    fun everyExportedFieldMatchesTheSchemaTextColumn() {
        entities.forEach { entity ->
            val table = entity.getString("tableName")
            val pk = entity.getJSONObject("primaryKey").getJSONArray("columnNames").strings()
            val fields = entity.getJSONArray("fields").objects().map { field ->
                val name = field.getString("columnName")
                val position = pk.indexOf(name) + 1
                // Allowed difference: the null rule of a primary-key column is not compared.
                val notNull = if (position > 0) 0 else if (field.optBoolean("notNull", false)) 1 else 0
                val default = if (field.has("defaultValue")) field.getString("defaultValue") else null
                "$name ${field.getString("affinity")} notnull=$notNull default=$default pk=$position"
            }
            assertWithMessage("fields of $table").that(fields).isEqualTo(ddlSchema.columns(table))
        }
    }

    @Test
    fun everyExportedPrimaryKeyMatchesTheSchemaText() {
        entities.forEach { entity ->
            val table = entity.getString("tableName")
            val key = entity.getJSONObject("primaryKey")
            val columns = key.getJSONArray("columnNames").strings()
            assertWithMessage("primary key of $table").that(columns).isEqualTo(ddlSchema.primaryKey(table))
            // Only a single INTEGER key named `id` is a row id that the database assigns. A natural
            // INTEGER key, such as `policy_state.sim_id` (-1 is the global row), is set by the caller.
            // `baseline_held.id` is the exception: the baseline store chooses it, so it is a plain key.
            val rowId = columns == listOf("id") && ddlSchema.columnTypes(table)["id"] == "INTEGER" &&
                table != "baseline_held"
            assertWithMessage("autoGenerate of $table").that(key.getBoolean("autoGenerate")).isEqualTo(rowId)
        }
    }

    @Test
    fun everyExportedIndexMatchesTheSchemaText() {
        val names = ddlSchema.namedIndexes()
        entities.forEach { entity ->
            val table = entity.getString("tableName")
            val indices = entity.optJSONArray("indices")?.objects().orEmpty().map { index ->
                val name = index.getString("name")
                val unique = if (index.getBoolean("unique")) 1 else 0
                val cols = index.getJSONArray("columnNames").strings().joinToString()
                when {
                    name in names -> "index $name unique=$unique ($cols)"
                    unique == 1 -> "unique ($cols)"
                    else -> "extra index $name ($cols)"
                }
            }.sorted()
            assertWithMessage("indexes of $table").that(indices).isEqualTo(ddlSchema.indexes(table, names))
        }
    }

    @Test
    fun everyExportedForeignKeyMatchesTheSchemaText() {
        entities.forEach { entity ->
            val table = entity.getString("tableName")
            val keys = entity.optJSONArray("foreignKeys")?.objects().orEmpty().map { key ->
                "(${key.getJSONArray("columns").strings().joinToString()}) -> ${key.getString("table")}" +
                    "(${key.getJSONArray("referencedColumns").strings().joinToString()}) " +
                    "delete=${key.getString("onDelete")} update=${key.getString("onUpdate")}"
            }.sorted()
            assertWithMessage("foreign keys of $table").that(keys).isEqualTo(ddlSchema.foreignKeys(table))
        }
    }

    @Test
    fun theExportedSqlMakesTheSameTablesAsTheSchemaText() {
        val exported = SQLiteDatabase.create(null)
        try {
            entities.forEach { entity ->
                val table = entity.getString("tableName")
                exported.execSQL(entity.getString("createSql").replace(TABLE_NAME, table))
                entity.optJSONArray("indices")?.objects().orEmpty().forEach { index ->
                    exported.execSQL(index.getString("createSql").replace(TABLE_NAME, table))
                }
            }
            val exportedSchema = SchemaInspector { exported.rawQuery(it, null) }
            val names = ddlSchema.namedIndexes()
            assertThat(exportedSchema.tables()).containsExactlyElementsIn(ddlSchema.tables()).inOrder()
            ddlSchema.tables().forEach { table ->
                assertWithMessage("columns of $table").that(exportedSchema.columns(table))
                    .isEqualTo(ddlSchema.columns(table))
                assertWithMessage("indexes of $table").that(exportedSchema.indexes(table, names))
                    .isEqualTo(ddlSchema.indexes(table, names))
                assertWithMessage("foreign keys of $table").that(exportedSchema.foreignKeys(table))
                    .isEqualTo(ddlSchema.foreignKeys(table))
            }
        } finally {
            exported.close()
        }
    }

    @Test
    fun theExportIsCurrentWithTheEntities() {
        // Room writes the identity hash of the compiled entities into every new database. A checked-in
        // export with another hash is older than the entities.
        val hash = database.getString("identityHash")
        val room = NightJarDatabase.buildInMemory(RuntimeEnvironment.getApplication())
        try {
            val compiled = room.openHelper.readableDatabase
                .query("SELECT identity_hash FROM room_master_table WHERE id = 42")
                .rows { getString(0) }
            assertThat(compiled).containsExactly(hash)
        } finally {
            room.close()
        }
        assertThat(hash).matches("[0-9a-f]{32}")
        assertThat(database.getJSONArray("setupQueries").strings().joinToString("\n")).contains("'$hash'")
    }

    private fun JSONArray.objects(): List<JSONObject> = List(length()) { getJSONObject(it) }

    private fun JSONArray.strings(): List<String> = List(length()) { getString(it) }

    private companion object {
        const val TABLE_NAME = "\${TABLE_NAME}"
    }
}
