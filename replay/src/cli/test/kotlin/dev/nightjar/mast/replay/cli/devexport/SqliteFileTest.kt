package dev.nightjar.mast.replay.cli.devexport

import com.google.common.truth.Truth.assertThat
import org.junit.Assert.assertThrows
import org.junit.Test
import java.io.File

/**
 * The PC SQLite reader against a real SQLite file (made by the SQLite library of Python, see
 * make_sqlite_golden.py next to it). The values follow the formulas of that script.
 */
class SqliteFileTest {
    private val golden = File("src/test/resources/devexport/sqlite-golden.sqlite")

    private fun n(i: Int): Long = if (i % 2 == 0) KNOWN[i % KNOWN.size] else -31L * i * i

    private fun t(i: Int): String = if (i == 7) "पंक्ति 7" else "row-$i"

    private fun b(i: Int): ByteArray = ByteArray(if (i == 1000) 5000 else i % 50) { j -> ((i * j) and 0xFF).toByte() }

    @Test
    fun `the schema lists the user tables with their text`() {
        SqliteFile.open(golden).use { db ->
            val tables = db.tables().associateBy { it.name }

            assertThat(tables.keys).containsExactly("value_rows", "table_key")
            assertThat(tables.getValue("table_key").sql).contains("PRIMARY KEY(`k`)")
        }
    }

    @Test
    fun `every row comes in rowid order with every value type, through interior and overflow pages`() {
        SqliteFile.open(golden).use { db ->
            val table = db.tables().single { it.name == "value_rows" }
            val rows = ArrayList<Pair<Long, List<Any?>>>()

            db.scan(table.rootPage) { rowid, values -> rows += rowid to values; true }

            assertThat(rows.map { it.first }).isEqualTo((1L..2000L).toList())
            for ((rowid, values) in rows) {
                val i = rowid.toInt()
                assertThat(values[0]).isNull()
                assertThat(values[1]).isEqualTo(n(i))
                // SQLite may keep a whole REAL value as an integer on disk.
                assertThat((values[2] as Number).toDouble()).isEqualTo(i / 8.0)
                assertThat(values[3]).isEqualTo(t(i))
                assertThat(values[4] as ByteArray).isEqualTo(b(i))
                assertThat(values[5]).isNull()
                assertThat(values[6]).isEqualTo((i % 2).toLong())
            }
        }
    }

    @Test
    fun `one row is found by its rowid and a missing rowid gives null`() {
        SqliteFile.open(golden).use { db ->
            val root = db.tables().single { it.name == "value_rows" }.rootPage

            assertThat(db.row(root, 1000)?.get(4) as ByteArray).isEqualTo(b(1000))
            for (i in listOf(1, 2, 999, 1001, 2000)) assertThat(db.row(root, i.toLong())?.get(1)).isEqualTo(n(i))
            assertThat(db.row(root, 0)).isNull()
            assertThat(db.row(root, 2001)).isNull()
        }
    }

    @Test
    fun `the zip entry path reads the same rows from memory`() {
        SqliteFile.of(golden.readBytes()).use { db ->
            val root = db.tables().single { it.name == "value_rows" }.rootPage
            var count = 0
            db.scan(root) { _, _ -> count++; true }
            assertThat(count).isEqualTo(2000)
        }
    }

    @Test
    fun `the rowid alias is the inline or the one-column table primary key of type INTEGER`() {
        SqliteFile.open(golden).use { db ->
            val tables = db.tables().associateBy { it.name }
            val keys = SqliteFile.columnsOf(tables.getValue("table_key").sql)
            val values = SqliteFile.columnsOf(tables.getValue("value_rows").sql)

            assertThat(keys).containsExactly(SqliteColumn("k", true), SqliteColumn("v", false)).inOrder()
            assertThat(values.map { it.name }).containsExactly("id", "n", "f", "t", "b", "z", "d").inOrder()
            assertThat(values.filter { it.rowidAlias }.map { it.name }).containsExactly("id")
        }
        val room = "CREATE TABLE `events` (`id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, `boot_id` TEXT NOT NULL, " +
            "`emergency` INTEGER NOT NULL DEFAULT 0, FOREIGN KEY(`sim_id`) REFERENCES `sims`(`id`) ON UPDATE NO ACTION)"
        assertThat(SqliteFile.columnsOf(room).map { it.name }).containsExactly("id", "boot_id", "emergency").inOrder()
    }

    @Test
    fun `a file that is not a database, or a cut database, is refused without reading past it`() {
        assertThrows(SqliteFormatException::class.java) { SqliteFile.of(ByteArray(10)) }
        assertThrows(SqliteFormatException::class.java) { SqliteFile.of(ByteArray(4096) { 'x'.code.toByte() }) }

        // The first 4 pages only: the schema reads, a walk into a later page fails cleanly.
        SqliteFile.of(golden.readBytes().copyOf(4 * 1024)).use { db ->
            val root = db.tables().single { it.name == "value_rows" }.rootPage
            assertThrows(SqliteFormatException::class.java) { db.scan(root) { _, _ -> true } }
        }
    }

    @Test
    fun `a page that points back to itself is refused`() {
        val bytes = golden.readBytes()
        val root = SqliteFile.of(bytes).use { db -> db.tables().single { it.name == "value_rows" }.rootPage }
        val offset = (root - 1) * 1024
        // The root is an interior page: point its right child at itself.
        assertThat(bytes[offset].toInt()).isEqualTo(0x05)
        bytes[offset + 8] = 0
        bytes[offset + 9] = 0
        bytes[offset + 10] = (root shr 8).toByte()
        bytes[offset + 11] = root.toByte()

        SqliteFile.of(bytes).use { db ->
            assertThrows(SqliteFormatException::class.java) { db.scan(root) { _, _ -> true } }
        }
    }

    private companion object {
        val KNOWN = longArrayOf(
            0, 1, -1, 127, -128, 32767, -32768, 8388607, -8388608, 2147483647, -2147483648,
            140737488355327, Long.MAX_VALUE, Long.MIN_VALUE,
        )
    }
}
