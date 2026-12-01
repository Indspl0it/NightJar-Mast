package dev.nightjar.mast.replay.cli.devexport

import java.io.Closeable
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.util.BitSet

/** A SQLite file that this reader cannot read. The message says where and why. */
class SqliteFormatException(message: String) : IOException(message)

/** One table of the schema: its name, its root page and its `CREATE TABLE` text. */
data class SqliteTable(val name: String, val rootPage: Int, val sql: String)

/** One column of a table. [rowidAlias] is true for an `INTEGER PRIMARY KEY` column. */
data class SqliteColumn(val name: String, val rowidAlias: Boolean)

/**
 * A small read-only reader of SQLite database files, for the developer export on a PC. It reads
 * table b-trees only: the schema table and the rows of one table, all rows in rowid order or one
 * row by its rowid. Indexes, views, WAL files and write-ahead data are not read: the export is a
 * closed file in rollback journal mode.
 *
 * Values come as null, [Long], [Double], [String] (UTF-8) or [ByteArray].
 *
 * The file is untrusted. Each page number, cell offset, length and overflow chain is checked
 * against the file and hard caps, a page is never visited twice in one walk, and a problem throws
 * [SqliteFormatException]. Nothing is read past the file.
 */
class SqliteFile private constructor(
    private val pages: PageSource,
    private val pageSize: Int,
    private val usable: Int,
    private val pageCount: Long,
) : Closeable {

    /** Reads bytes of the file at an offset. */
    internal interface PageSource : Closeable {
        val size: Long

        fun read(offset: Long, into: ByteArray)
    }

    private val cache = object : LinkedHashMap<Int, ByteArray>(CACHE_PAGES, LOAD_FACTOR, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<Int, ByteArray>?): Boolean = size > CACHE_PAGES
    }

    override fun close() = pages.close()

    /** The tables of the schema, without the internal `sqlite_` tables. */
    fun tables(): List<SqliteTable> {
        val out = ArrayList<SqliteTable>()
        scan(SCHEMA_ROOT) { _, values ->
            val type = values.getOrNull(0) as? String
            val name = values.getOrNull(1) as? String
            val root = values.getOrNull(3) as? Long
            val sql = values.getOrNull(4) as? String
            if (type == "table" && name != null && root != null && sql != null && !name.startsWith("sqlite_")) {
                if (root !in 1..Int.MAX_VALUE.toLong()) throw SqliteFormatException("The table $name has a bad root page.")
                out += SqliteTable(name, root.toInt(), sql)
            }
            out.size < MAX_TABLES
        }
        return out
    }

    /**
     * Visits each row of the table at [rootPage] in rowid order with its rowid and values. The
     * walk stops when [visit] returns false.
     */
    fun scan(rootPage: Int, visit: (rowid: Long, values: List<Any?>) -> Boolean) {
        val seen = BitSet()
        // Each stack item is a page and the next cell to read; an interior page goes on after a child.
        val stack = ArrayDeque<IntArray>()
        stack.addLast(intArrayOf(enter(rootPage, seen), 0))
        while (true) {
            val top = stack.lastOrNull() ?: return
            val pageNo = top[0]
            val page = page(pageNo)
            val header = headerOffset(pageNo)
            val count = cellCount(page, header)
            when (pageType(page, header)) {
                LEAF_TABLE -> {
                    stack.removeLast()
                    for (i in 0 until count) {
                        val (rowid, values) = leafCell(page, header, i)
                        if (!visit(rowid, values)) return
                    }
                }
                INTERIOR_TABLE -> {
                    val next = top[1]
                    top[1] = next + 1
                    val child = when {
                        next < count -> u32(page, cellOffset(page, header, INTERIOR_HEADER, next))
                        next == count -> u32(page, header + RIGHT_CHILD_AT)
                        else -> {
                            stack.removeLast()
                            continue
                        }
                    }
                    if (stack.size >= MAX_DEPTH) throw SqliteFormatException("The b-tree at page $rootPage is too deep.")
                    stack.addLast(intArrayOf(enter(child, seen), 0))
                }
                else -> throw SqliteFormatException("Page $pageNo is not a table b-tree page.")
            }
        }
    }

    /** The values of the row [rowid] of the table at [rootPage], or null when there is no such row. */
    fun row(rootPage: Int, rowid: Long): List<Any?>? {
        val seen = BitSet()
        var pageNo = enter(rootPage, seen)
        repeat(MAX_DEPTH) {
            val page = page(pageNo)
            val header = headerOffset(pageNo)
            val count = cellCount(page, header)
            when (pageType(page, header)) {
                LEAF_TABLE -> {
                    var low = 0
                    var high = count - 1
                    while (low <= high) {
                        val mid = (low + high) ushr 1
                        val at = cellOffset(page, header, LEAF_HEADER, mid)
                        val key = varint(page, varint(page, at).next)
                        when {
                            key.value < rowid -> low = mid + 1
                            key.value > rowid -> high = mid - 1
                            else -> return leafCell(page, header, mid).second
                        }
                    }
                    return null
                }
                INTERIOR_TABLE -> {
                    // The first cell whose key is at or above the rowid holds it; else the right child.
                    var low = 0
                    var high = count
                    while (low < high) {
                        val mid = (low + high) ushr 1
                        val key = varint(page, cellOffset(page, header, INTERIOR_HEADER, mid) + CHILD_BYTES).value
                        if (key < rowid) low = mid + 1 else high = mid
                    }
                    val child = if (low < count) {
                        u32(page, cellOffset(page, header, INTERIOR_HEADER, low))
                    } else {
                        u32(page, header + RIGHT_CHILD_AT)
                    }
                    pageNo = enter(child, seen)
                }
                else -> throw SqliteFormatException("Page $pageNo is not a table b-tree page.")
            }
        }
        throw SqliteFormatException("The b-tree at page $rootPage is too deep.")
    }

    // Pages.

    private fun enter(pageNo: Int, seen: BitSet): Int {
        if (pageNo < 1 || pageNo > pageCount) throw SqliteFormatException("Page $pageNo is outside the file.")
        if (seen.get(pageNo)) throw SqliteFormatException("Page $pageNo comes twice in one b-tree.")
        seen.set(pageNo)
        return pageNo
    }

    private fun page(pageNo: Int): ByteArray {
        cache[pageNo]?.let { return it }
        if (pageNo < 1 || pageNo > pageCount) throw SqliteFormatException("Page $pageNo is outside the file.")
        val bytes = ByteArray(pageSize)
        pages.read((pageNo - 1).toLong() * pageSize, bytes)
        cache[pageNo] = bytes
        return bytes
    }

    /** Page 1 holds the 100-byte file header before its b-tree header. */
    private fun headerOffset(pageNo: Int): Int = if (pageNo == 1) FILE_HEADER else 0

    private fun pageType(page: ByteArray, header: Int): Int = u8(page, header)

    private fun cellCount(page: ByteArray, header: Int): Int {
        val count = u16(page, header + CELL_COUNT_AT)
        val headerSize = if (pageType(page, header) == INTERIOR_TABLE) INTERIOR_HEADER else LEAF_HEADER
        if (header + headerSize + count * 2 > usable) throw SqliteFormatException("A page has more cells than fit.")
        return count
    }

    private fun cellOffset(page: ByteArray, header: Int, headerSize: Int, index: Int): Int {
        val at = u16(page, header + headerSize + index * 2)
        if (at < header + headerSize || at >= usable) throw SqliteFormatException("A cell is outside its page.")
        return at
    }

    // Cells and records.

    private fun leafCell(page: ByteArray, header: Int, index: Int): Pair<Long, List<Any?>> {
        val at = cellOffset(page, header, LEAF_HEADER, index)
        val size = varint(page, at)
        val rowid = varint(page, size.next)
        if (size.value < 0 || size.value > MAX_RECORD_BYTES) throw SqliteFormatException("A row of ${size.value} bytes is too large.")
        val payload = payload(page, rowid.next, size.value.toInt())
        return rowid.value to record(payload)
    }

    /** The payload of [total] bytes that starts at [at], with its overflow pages. */
    private fun payload(page: ByteArray, at: Int, total: Int): ByteArray {
        val maxLocal = usable - LEAF_RESERVE
        val local = if (total <= maxLocal) {
            total
        } else {
            val minLocal = (usable - MIN_LOCAL_RESERVE) * MIN_LOCAL_NUMERATOR / MIN_LOCAL_DENOMINATOR - MIN_LOCAL_OFFSET
            val k = minLocal + (total - minLocal) % (usable - CHILD_BYTES)
            if (k <= maxLocal) k else minLocal
        }
        val out = ByteArray(total)
        if (at + local > usable) throw SqliteFormatException("A row is longer than its page.")
        System.arraycopy(page, at, out, 0, local)
        if (local == total) return out
        if (at + local + CHILD_BYTES > usable) throw SqliteFormatException("A row overflow pointer is outside its page.")
        var next = u32(page, at + local)
        var filled = local
        val seen = BitSet()
        while (filled < total) {
            val overflow = page(enter(next, seen))
            val take = minOf(usable - CHILD_BYTES, total - filled)
            System.arraycopy(overflow, CHILD_BYTES, out, filled, take)
            filled += take
            next = u32(overflow, 0)
        }
        return out
    }

    private fun record(payload: ByteArray): List<Any?> {
        val headerSize = varint(payload, 0)
        if (headerSize.value < 1 || headerSize.value > payload.size) throw SqliteFormatException("A row header is broken.")
        val end = headerSize.value.toInt()
        val types = ArrayList<Long>()
        var at = headerSize.next
        while (at < end) {
            val type = varint(payload, at)
            types += type.value
            at = type.next
            if (types.size > MAX_COLUMNS) throw SqliteFormatException("A row has too many columns.")
        }
        var body = end
        return types.map { type ->
            val length = serialLength(type)
            if (length > payload.size - body) throw SqliteFormatException("A row value is longer than the row.")
            val start = body
            body += length
            value(payload, start, length, type)
        }
    }

    private fun serialLength(type: Long): Int = when {
        type == 0L || type == 8L || type == 9L -> 0
        type in 1L..4L -> type.toInt()
        type == 5L -> INT48_BYTES
        type == 6L || type == 7L -> LONG_BYTES
        type >= FIRST_BLOB -> ((type - FIRST_BLOB) / 2).coerceAtMost(MAX_RECORD_BYTES.toLong()).toInt()
        else -> throw SqliteFormatException("A row has the reserved value type $type.")
    }

    private fun value(bytes: ByteArray, at: Int, length: Int, type: Long): Any? = when {
        type == 0L -> null
        type == 8L -> 0L
        type == 9L -> 1L
        type in 1L..6L -> signed(bytes, at, length)
        type == 7L -> Double.fromBits(signed(bytes, at, LONG_BYTES))
        type % 2 == 0L -> bytes.copyOfRange(at, at + length)
        else -> String(bytes, at, length, Charsets.UTF_8)
    }

    private fun signed(bytes: ByteArray, at: Int, length: Int): Long {
        var v = bytes[at].toLong()
        for (i in 1 until length) v = (v shl BYTE_BITS) or (bytes[at + i].toLong() and BYTE_MASK)
        return v
    }

    private class Varint(val value: Long, val next: Int)

    /** The SQLite varint at [at]: 1 to 9 bytes, big-endian, the 9th byte with all 8 bits. */
    private fun varint(bytes: ByteArray, at: Int): Varint {
        var v = 0L
        for (i in 0 until VARINT_MAX) {
            val p = at + i
            if (p < 0 || p >= bytes.size) throw SqliteFormatException("A number runs past its page.")
            val b = bytes[p].toLong() and BYTE_MASK
            if (i == VARINT_MAX - 1) return Varint((v shl BYTE_BITS) or b, p + 1)
            v = (v shl VARINT_BITS) or (b and VARINT_LOW)
            if (b and VARINT_MORE == 0L) return Varint(v, p + 1)
        }
        throw SqliteFormatException("A number is broken.")
    }

    private fun u8(bytes: ByteArray, at: Int): Int {
        if (at < 0 || at >= bytes.size) throw SqliteFormatException("A field runs past its page.")
        return bytes[at].toInt() and BYTE_MASK.toInt()
    }

    private fun u16(bytes: ByteArray, at: Int): Int = (u8(bytes, at) shl BYTE_BITS) or u8(bytes, at + 1)

    private fun u32(bytes: ByteArray, at: Int): Int {
        val v = (u16(bytes, at).toLong() shl (2 * BYTE_BITS)) or u16(bytes, at + 2).toLong()
        if (v > Int.MAX_VALUE) throw SqliteFormatException("Page $v is outside the file.")
        return v.toInt()
    }

    companion object {
        private const val SCHEMA_ROOT = 1
        private const val FILE_HEADER = 100
        private const val LEAF_TABLE = 0x0D
        private const val INTERIOR_TABLE = 0x05
        private const val LEAF_HEADER = 8
        private const val INTERIOR_HEADER = 12
        private const val CELL_COUNT_AT = 3
        private const val RIGHT_CHILD_AT = 8
        private const val CHILD_BYTES = 4
        private const val LEAF_RESERVE = 35
        private const val MIN_LOCAL_RESERVE = 12
        private const val MIN_LOCAL_NUMERATOR = 32
        private const val MIN_LOCAL_DENOMINATOR = 255
        private const val MIN_LOCAL_OFFSET = 23
        private const val FIRST_BLOB = 12L
        private const val INT48_BYTES = 6
        private const val LONG_BYTES = 8
        private const val BYTE_BITS = 8
        private const val BYTE_MASK = 0xFFL
        private const val VARINT_MAX = 9
        private const val VARINT_BITS = 7
        private const val VARINT_LOW = 0x7FL
        private const val VARINT_MORE = 0x80L
        private const val MAGIC = "SQLite format 3\u0000"
        private const val PAGE_SIZE_AT = 16
        private const val RESERVED_AT = 20
        private const val ENCODING_AT = 56
        private const val UTF8 = 1
        private const val MIN_PAGE = 512
        private const val MAX_PAGE = 65_536
        private const val MIN_USABLE = 480
        private const val CACHE_PAGES = 256
        private const val LOAD_FACTOR = 0.75f

        /** The deepest b-tree walked. A real file of the export is a few levels deep. */
        const val MAX_DEPTH: Int = 64

        /** The largest row read. */
        const val MAX_RECORD_BYTES: Int = 16 * 1024 * 1024

        /** The most columns in a row: the SQLite limit. */
        const val MAX_COLUMNS: Int = 2_000

        /** The most tables read from the schema. */
        const val MAX_TABLES: Int = 1_000

        /** Opens [file] for reading. */
        fun open(file: File): SqliteFile {
            val raf = try {
                RandomAccessFile(file, "r")
            } catch (e: IOException) {
                throw SqliteFormatException("The database ${file.name} cannot be opened: ${e.message}")
            }
            val source = object : PageSource {
                override val size: Long = raf.length()

                override fun read(offset: Long, into: ByteArray) {
                    if (offset < 0 || offset > size - into.size) throw SqliteFormatException("A page is outside the file.")
                    raf.seek(offset)
                    raf.readFully(into)
                }

                override fun close() = raf.close()
            }
            return try {
                of(source)
            } catch (e: IOException) {
                raf.close()
                throw e
            }
        }

        /** Reads a database that is in memory, for example the database entry of a zip. */
        fun of(bytes: ByteArray): SqliteFile = of(
            object : PageSource {
                override val size: Long = bytes.size.toLong()

                override fun read(offset: Long, into: ByteArray) {
                    if (offset < 0 || offset > size - into.size) throw SqliteFormatException("A page is outside the file.")
                    System.arraycopy(bytes, offset.toInt(), into, 0, into.size)
                }

                override fun close() = Unit
            },
        )

        private fun of(source: PageSource): SqliteFile {
            if (source.size < FILE_HEADER) throw SqliteFormatException("The file is too short for a SQLite database.")
            val header = ByteArray(FILE_HEADER)
            source.read(0, header)
            if (String(header, 0, MAGIC.length, Charsets.ISO_8859_1) != MAGIC) {
                throw SqliteFormatException("The file is not a SQLite database.")
            }
            val raw = ((header[PAGE_SIZE_AT].toInt() and 0xFF) shl BYTE_BITS) or (header[PAGE_SIZE_AT + 1].toInt() and 0xFF)
            val pageSize = if (raw == 1) MAX_PAGE else raw
            if (pageSize !in MIN_PAGE..MAX_PAGE || pageSize and (pageSize - 1) != 0) {
                throw SqliteFormatException("The page size $pageSize is not valid.")
            }
            val usable = pageSize - (header[RESERVED_AT].toInt() and 0xFF)
            if (usable < MIN_USABLE) throw SqliteFormatException("The usable page size $usable is too small.")
            val encoding = header[ENCODING_AT + 3].toInt() and 0xFF
            if (encoding != UTF8 && encoding != 0) throw SqliteFormatException("Only UTF-8 databases are read.")
            val pageCount = source.size / pageSize
            if (pageCount < 1) throw SqliteFormatException("The file has no full page.")
            return SqliteFile(source, pageSize, usable, pageCount)
        }

        /**
         * The columns of a `CREATE TABLE` text, in order. Table constraints are left out. A column
         * is the rowid alias when it is declared `INTEGER PRIMARY KEY`, or when it is the one
         * column of a table `PRIMARY KEY` and its type is `INTEGER`.
         */
        fun columnsOf(sql: String): List<SqliteColumn> {
            val open = sql.indexOf('(')
            val close = sql.lastIndexOf(')')
            if (open < 0 || close <= open) throw SqliteFormatException("The table text has no column list.")
            val parts = splitTopLevel(sql.substring(open + 1, close))
            val names = ArrayList<Pair<String, String>>()
            var tablePrimary: List<String>? = null
            for (part in parts) {
                val text = part.trim()
                if (text.isEmpty()) continue
                val first = text.takeWhile { !it.isWhitespace() && it != '(' }.uppercase()
                if (first == "PRIMARY") {
                    val inner = text.substringAfter('(', "").substringBeforeLast(')', "")
                    tablePrimary = splitTopLevel(inner).map { unquote(it.trim()).first }
                    continue
                }
                if (first in TABLE_CONSTRAINTS) continue
                val (name, rest) = unquote(text)
                names += name to rest.trim().uppercase()
            }
            return names.map { (name, rest) ->
                val inline = INLINE_ALIAS.containsMatchIn(rest)
                val table = tablePrimary?.singleOrNull() == name && rest.startsWith("INTEGER") &&
                    rest.takeWhile { !it.isWhitespace() } == "INTEGER"
                SqliteColumn(name, inline || table)
            }
        }

        private val TABLE_CONSTRAINTS = setOf("CONSTRAINT", "FOREIGN", "UNIQUE", "CHECK")
        private val INLINE_ALIAS = Regex("^INTEGER\\s+PRIMARY\\s+KEY\\b")

        /** [text] split at the commas outside brackets and quotes. */
        private fun splitTopLevel(text: String): List<String> {
            val out = ArrayList<String>()
            var depth = 0
            var quote: Char? = null
            val current = StringBuilder()
            for (c in text) {
                val q = quote
                when {
                    q != null -> {
                        if (c == q || (q == '[' && c == ']')) quote = null
                    }
                    c == '`' || c == '"' || c == '\'' || c == '[' -> quote = c
                    c == '(' -> depth++
                    c == ')' -> depth--
                    c == ',' && depth == 0 -> {
                        out += current.toString()
                        current.clear()
                        continue
                    }
                }
                current.append(c)
            }
            out += current.toString()
            return out
        }

        /** The first name of [text] without its quotes, and the text after it. */
        private fun unquote(text: String): Pair<String, String> {
            val first = text.firstOrNull() ?: return "" to ""
            val end = when (first) {
                '`', '"', '\'' -> first
                '[' -> ']'
                else -> null
            }
            if (end == null) {
                val name = text.takeWhile { !it.isWhitespace() }
                return name to text.substring(name.length)
            }
            val stop = text.indexOf(end, startIndex = 1)
            if (stop < 0) throw SqliteFormatException("A column name has no closing quote.")
            return text.substring(1, stop) to text.substring(stop + 1)
        }
    }
}
