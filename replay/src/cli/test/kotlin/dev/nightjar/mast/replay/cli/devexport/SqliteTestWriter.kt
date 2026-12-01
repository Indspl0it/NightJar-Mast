package dev.nightjar.mast.replay.cli.devexport

import java.io.ByteArrayOutputStream
import java.io.File

/**
 * Writes a small SQLite database file of table b-trees, for the tests of the PC export reader. It
 * writes what SQLite itself writes for these tables (page size 65536, rollback journal, UTF-8), so
 * the SQLite library also opens the file; [SqliteFileTest] checks the reader on a file made by the
 * SQLite library. Values are null, [Long], [String] or [ByteArray]. Rows must fit in one page.
 */
internal object SqliteTestWriter {
    /** One table: its name, its `CREATE TABLE` text and its rows (rowid, values). */
    class Table(val name: String, val sql: String, val rows: List<Pair<Long, List<Any?>>>)

    private const val PAGE = 65_536
    private const val FILE_HEADER = 100
    private const val LEAF = 0x0D
    private const val INTERIOR = 0x05
    private const val MAX_LOCAL = PAGE - 35
    private const val LEAF_HEADER = 8
    private const val INTERIOR_HEADER = 12

    fun write(file: File, tables: List<Table>) {
        val pages = ArrayList<ByteArray>()
        pages += ByteArray(PAGE) // page 1: the header and the schema
        val schema = tables.mapIndexed { i, table ->
            val root = tree(pages, table.rows)
            (i + 1).toLong() to listOf<Any?>("table", table.name, table.name, root.toLong(), table.sql)
        }
        val schemaCells = schema.map { (rowid, values) -> leafCell(rowid, values) }
        val first = page(LEAF, schemaCells, null, FILE_HEADER) ?: error("The schema does not fit in page 1.")
        System.arraycopy(first, FILE_HEADER, pages[0], FILE_HEADER, PAGE - FILE_HEADER)
        header(pages[0], pages.size)
        file.outputStream().use { out -> pages.forEach(out::write) }
    }

    /** Writes the b-tree of [rows] and returns its root page number. */
    private fun tree(pages: MutableList<ByteArray>, rows: List<Pair<Long, List<Any?>>>): Int {
        // Leaf level: (page number, largest rowid).
        var level = ArrayList<Pair<Int, Long>>()
        var cells = ArrayList<ByteArray>()
        var used = 0
        var lastKey = 0L
        fun flushLeaf() {
            pages += page(LEAF, cells, null, 0) ?: error("A leaf does not fit.")
            level += pages.size to lastKey
            cells = ArrayList()
            used = 0
        }
        for ((rowid, values) in rows.sortedBy { it.first }) {
            val cell = leafCell(rowid, values)
            if (cells.isNotEmpty() && !fits(LEAF_HEADER, cells.size + 1, used + cell.size)) flushLeaf()
            cells += cell
            used += cell.size
            lastKey = rowid
        }
        if (cells.isNotEmpty() || level.isEmpty()) flushLeaf()
        while (level.size > 1) {
            val next = ArrayList<Pair<Int, Long>>()
            // The children of one interior page; the last one becomes its right child.
            var group = ArrayList<Pair<Int, Long>>()
            var groupUsed = 0
            fun flushInterior() {
                val right = group.last()
                val inner = group.dropLast(1).map { (child, key) -> interiorCell(child, key) }
                pages += page(INTERIOR, inner, right.first, 0) ?: error("An interior page does not fit.")
                next += pages.size to right.second
                group = ArrayList()
                groupUsed = 0
            }
            for (entry in level) {
                // Adding a child turns the current last child into a cell.
                val last = group.lastOrNull()
                val grown = groupUsed + (last?.let { interiorCell(it.first, it.second).size } ?: 0)
                if (last != null && !fits(INTERIOR_HEADER, group.size, grown)) flushInterior()
                group.lastOrNull()?.let { groupUsed += interiorCell(it.first, it.second).size }
                group += entry
            }
            flushInterior()
            level = next
        }
        return level.single().first
    }

    private fun fits(headerSize: Int, cellCount: Int, cellBytes: Int): Boolean = headerSize + cellCount * 2 + cellBytes <= PAGE

    /** A b-tree page with [cells], or null when they do not fit. */
    private fun page(type: Int, cells: List<ByteArray>, rightChild: Int?, offset: Int): ByteArray? {
        val headerSize = if (type == INTERIOR) INTERIOR_HEADER else LEAF_HEADER
        val pointersEnd = offset + headerSize + cells.size * 2
        val content = cells.sumOf { it.size }
        if (pointersEnd + content > PAGE) return null
        val page = ByteArray(PAGE)
        var at = PAGE
        cells.forEachIndexed { i, cell ->
            at -= cell.size
            System.arraycopy(cell, 0, page, at, cell.size)
            putU16(page, offset + headerSize + i * 2, at)
        }
        page[offset] = type.toByte()
        putU16(page, offset + 3, cells.size)
        putU16(page, offset + 5, if (at == PAGE) 0 else at)
        if (rightChild != null) putU32(page, offset + 8, rightChild)
        return page
    }

    private fun leafCell(rowid: Long, values: List<Any?>): ByteArray {
        val payload = record(values)
        require(payload.size <= MAX_LOCAL) { "A row of ${payload.size} bytes needs overflow pages." }
        return varint(payload.size.toLong()) + varint(rowid) + payload
    }

    private fun interiorCell(child: Int, key: Long): ByteArray = ByteArray(4).also { putU32(it, 0, child) } + varint(key)

    private fun record(values: List<Any?>): ByteArray {
        val types = ByteArrayOutputStream()
        val body = ByteArrayOutputStream()
        for (value in values) {
            when (value) {
                null -> types.write(varint(0))
                is Long -> {
                    types.write(varint(6))
                    for (shift in 56 downTo 0 step 8) body.write((value shr shift).toInt() and 0xFF)
                }
                is String -> value.toByteArray(Charsets.UTF_8).let {
                    types.write(varint(13L + 2L * it.size))
                    body.write(it)
                }
                is ByteArray -> {
                    types.write(varint(12L + 2L * value.size))
                    body.write(value)
                }
                else -> error("No SQLite value type for ${value::class}.")
            }
        }
        val typeBytes = types.toByteArray()
        var headerSize = typeBytes.size + 1
        if (varint(headerSize.toLong()).size > 1) headerSize = typeBytes.size + varint(typeBytes.size + 2L).size
        return varint(headerSize.toLong()) + typeBytes + body.toByteArray()
    }

    /** A SQLite varint, for values below 2^56. */
    private fun varint(value: Long): ByteArray {
        require(value in 0 until (1L shl 56)) { "The test writer writes small varints only." }
        val groups = ArrayList<Int>()
        var rest = value
        do {
            groups += (rest and 0x7F).toInt()
            rest = rest ushr 7
        } while (rest != 0L)
        groups.reverse()
        return ByteArray(groups.size) { i -> (if (i < groups.size - 1) groups[i] or 0x80 else groups[i]).toByte() }
    }

    private fun header(page: ByteArray, pageCount: Int) {
        "SQLite format 3\u0000".toByteArray(Charsets.ISO_8859_1).copyInto(page)
        putU16(page, 16, 1) // 65536
        page[18] = 1
        page[19] = 1
        page[20] = 0
        page[21] = 64
        page[22] = 32
        page[23] = 32
        putU32(page, 24, 1)
        putU32(page, 28, pageCount)
        putU32(page, 40, 1)
        putU32(page, 44, 4)
        putU32(page, 56, 1)
        putU32(page, 92, 1)
        putU32(page, 96, 3_045_000)
    }

    private fun putU16(bytes: ByteArray, at: Int, value: Int) {
        bytes[at] = (value shr 8).toByte()
        bytes[at + 1] = value.toByte()
    }

    private fun putU32(bytes: ByteArray, at: Int, value: Int) {
        for (i in 0..3) bytes[at + i] = (value shr (24 - 8 * i)).toByte()
    }
}
