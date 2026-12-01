package dev.nightjar.mast.replay.cli.devexport

import dev.nightjar.mast.recorder.events.RecordedEvent
import dev.nightjar.mast.recorder.replay.source.EventPosition
import dev.nightjar.mast.recorder.replay.source.RecordedBoot
import dev.nightjar.mast.recorder.replay.source.RecordedEventReader
import dev.nightjar.mast.recorder.replay.source.RecordedEventSource
import dev.nightjar.mast.recorder.replay.source.RecordedGap
import dev.nightjar.mast.recorder.replay.source.ReplayRange
import dev.nightjar.mast.replay.engine.RecordedReplaySource
import dev.nightjar.mast.replay.engine.ReplayException
import dev.nightjar.mast.replay.engine.ReplayInput
import dev.nightjar.mast.replay.engine.ReplaySource
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flow
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import okio.ByteString.Companion.toByteString
import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.util.zip.ZipInputStream

/**
 * The recorded events of a developer export, read on a PC as the phone reads its own store.
 *
 * The export is the zip of the app's developer export (`manifest.json` and `recorder.sqlite`), or
 * the `recorder.sqlite` file alone. The database holds a plaintext copy of the recorder tables:
 * `events`, `monitoring_gaps`, and `sim_slots` (the SIM row id and the slot that SIM held at export
 * time).
 *
 * The rules are the phone's (the store reader of the on-phone replay):
 * - An event row gets the slot that its SIM row holds in `sim_slots`. An event with no SIM row is
 *   device-wide (slot -1). An event of a SIM with no slot is left out and counted in
 *   [unplacedRows]: no slot is known to be its slot.
 * - A gap of a SIM with no slot is given with no SIM, so it shows for every SIM.
 * So [RecordedEventSource] over this reader gives the same stream as on the phone.
 *
 * An export without the `sim_slots` or `monitoring_gaps` table was made by an older app. It is
 * refused, because its events cannot be placed on their SIMs and its gaps are not known.
 *
 * Limits: at most [MAX_EVENTS] events (the export copies at most that many), [MAX_GAPS] gaps and
 * [MAX_SIMS] SIM rows. A zip database larger than [MAX_ZIP_DATABASE_BYTES] must be unzipped first.
 */
class DevExportReader private constructor(private val db: SqliteFile) : RecordedEventReader, Closeable {

    private class Entry(val position: EventPosition, val rowid: Long)

    private class Index(val range: Triple<Long, Long, Set<Int>>, val boots: List<RecordedBoot>, val entries: Map<String, List<Entry>>)

    private val events: Table
    private val gapsTable: Table
    private val slots: Map<Long, Int?>
    private val lock = Any()
    private var index: Index? = null
    private var unplaced = 0L

    init {
        val tables = db.tables().associateBy { it.name }
        events = Table.of(tables[EVENTS] ?: throw refused("It has no $EVENTS table."), EVENT_COLUMNS)
        val simTable = Table.of(tables[SIM_SLOTS] ?: throw refused(OLDER_APP), listOf("id", "slot"))
        gapsTable = Table.of(tables[GAPS] ?: throw refused(OLDER_APP), GAP_COLUMNS)
        slots = readSlots(simTable)
    }

    /** How many event rows were left out because their SIM has no slot. */
    val unplacedRows: Long get() = synchronized(lock) { unplaced }

    override fun close() = db.close()

    override suspend fun boots(fromMs: Long, toMs: Long, sims: Set<Int>): List<RecordedBoot> =
        synchronized(lock) { build(fromMs, toMs, sims).also { index = it }.boots }

    override suspend fun events(
        bootId: String,
        fromMs: Long,
        toMs: Long,
        sims: Set<Int>,
        after: EventPosition?,
        limit: Int,
    ): List<RecordedEvent> = synchronized(lock) {
        if (fromMs >= toMs || limit <= 0) return@synchronized emptyList()
        val range = Triple(fromMs, toMs, sims)
        val current = index?.takeIf { it.range == range } ?: build(fromMs, toMs, sims).also { index = it }
        val list = current.entries[bootId].orEmpty()
        var next = if (after == null) 0 else firstAfter(list, after)
        val out = ArrayList<RecordedEvent>()
        while (out.size < limit && next < list.size) {
            val entry = list[next++]
            val values = db.row(events.root, entry.rowid) ?: continue
            val row = eventOf(entry.rowid, values) ?: continue
            out += row
        }
        out
    }

    override suspend fun gaps(fromMs: Long, toMs: Long): List<RecordedGap> = synchronized(lock) {
        val out = ArrayList<RecordedGap>()
        db.scan(gapsTable.root) { rowid, values ->
            val start = gapsTable.long(values, rowid, "start_ms") ?: throw SqliteFormatException("A gap has no start.")
            val end = gapsTable.long(values, rowid, "end_ms")
            if (start < toMs && (end == null || end >= fromMs)) {
                val cause = gapsTable.text(values, rowid, "cause") ?: throw SqliteFormatException("A gap has no cause.")
                val simId = gapsTable.long(values, rowid, "sim_id")
                // A SIM with no slot: the gap shows for every SIM.
                out += RecordedGap(start, end, cause, simId?.let { slots[it] })
                if (out.size > MAX_GAPS) throw SqliteFormatException("The export has more than $MAX_GAPS gaps.")
            }
            true
        }
        out
    }

    // Index.

    private fun build(fromMs: Long, toMs: Long, sims: Set<Int>): Index {
        val firstMs = LinkedHashMap<String, Long>()
        val entries = HashMap<String, MutableList<Entry>>()
        var count = 0
        var left = 0L
        if (fromMs < toMs) {
            db.scan(events.root) { rowid, values ->
                val row = eventOf(rowid, values, countUnplaced = false)
                if (row == null) {
                    left++
                    return@scan true
                }
                if (row.tsMs < fromMs || row.tsMs >= toMs || !matches(row.sim, sims)) return@scan true
                if (++count > MAX_EVENTS) throw SqliteFormatException("The export has more than $MAX_EVENTS events.")
                val first = firstMs[row.bootId]
                if (first == null || row.tsMs < first) firstMs[row.bootId] = row.tsMs
                entries.getOrPut(row.bootId) { ArrayList() }.add(Entry(EventPosition.of(row), rowid))
                true
            }
        }
        unplaced += left
        val boots = firstMs.map { (bootId, ms) -> RecordedBoot(bootId, ms) }
            .sortedWith(compareBy<RecordedBoot> { it.firstMs }.thenBy { it.bootId })
        return Index(Triple(fromMs, toMs, sims), boots, entries.mapValues { (_, list) -> list.sortedBy { it.position } })
    }

    /** The event of one row, or null when its SIM has no slot. A broken row throws. */
    private fun eventOf(rowid: Long, values: List<Any?>, countUnplaced: Boolean = true): RecordedEvent? {
        val t = events
        val simId = t.long(values, rowid, "sim_id")
        val sim = if (simId == null) {
            DEVICE_SLOT
        } else {
            slots[simId] ?: run {
                if (countUnplaced) unplaced++
                return null
            }
        }
        return RecordedEvent(
            bootId = t.text(values, rowid, "boot_id") ?: throw missing("boot_id"),
            source = t.int(values, rowid, "source") ?: throw missing("source"),
            seq = t.long(values, rowid, "seq") ?: throw missing("seq"),
            tsElapsedNs = t.long(values, rowid, "ts_elapsed_ns") ?: throw missing("ts_elapsed_ns"),
            tsMs = t.long(values, rowid, "ts_ms") ?: throw missing("ts_ms"),
            sim = sim,
            confidence = t.int(values, rowid, "confidence") ?: throw missing("confidence"),
            backend = t.text(values, rowid, "backend") ?: throw missing("backend"),
            type = t.int(values, rowid, "type") ?: throw missing("type"),
            schemaVersion = t.int(values, rowid, "schema_version") ?: throw missing("schema_version"),
            payload = (t.bytes(values, rowid, "payload") ?: ByteArray(0)).toByteString(),
            rawRefs = t.bytes(values, rowid, "raw_refs")?.toByteString(),
            cellKey = t.text(values, rowid, "cell_key"),
        )
    }

    private fun readSlots(table: Table): Map<Long, Int?> {
        val out = HashMap<Long, Int?>()
        db.scan(table.root) { rowid, values ->
            val id = table.long(values, rowid, "id") ?: throw SqliteFormatException("A SIM slot row has no id.")
            // A removed SIM has no slot; a slot that is not a small number is not trusted.
            out[id] = table.long(values, rowid, "slot")?.takeIf { it in 0..MAX_SLOT }?.toInt()
            if (out.size > MAX_SIMS) throw SqliteFormatException("The export has more than $MAX_SIMS SIM rows.")
            true
        }
        return out
    }

    /** One table with the places of the columns that the reader uses. */
    private class Table(val root: Int, private val places: Map<String, Int>, private val aliases: Set<String>) {
        private fun raw(values: List<Any?>, rowid: Long, column: String): Any? {
            if (column in aliases) return rowid
            val at = places[column] ?: return null
            return values.getOrNull(at)
        }

        fun long(values: List<Any?>, rowid: Long, column: String): Long? = when (val v = raw(values, rowid, column)) {
            null -> null
            is Long -> v
            else -> throw SqliteFormatException("The column $column is not a whole number.")
        }

        fun int(values: List<Any?>, rowid: Long, column: String): Int? = long(values, rowid, column)?.let {
            if (it !in Int.MIN_VALUE..Int.MAX_VALUE) throw SqliteFormatException("The column $column is out of range.")
            it.toInt()
        }

        fun text(values: List<Any?>, rowid: Long, column: String): String? = when (val v = raw(values, rowid, column)) {
            null -> null
            is String -> v
            else -> throw SqliteFormatException("The column $column is not text.")
        }

        fun bytes(values: List<Any?>, rowid: Long, column: String): ByteArray? = when (val v = raw(values, rowid, column)) {
            null -> null
            is ByteArray -> v
            is String -> v.toByteArray(Charsets.UTF_8)
            else -> throw SqliteFormatException("The column $column is not bytes.")
        }

        companion object {
            /** The table [table] with its [required] columns checked. */
            fun of(table: SqliteTable, required: List<String>): Table {
                val columns = SqliteFile.columnsOf(table.sql)
                val places = columns.withIndex().associate { (i, c) -> c.name to i }
                val absent = required.filter { it !in places }
                if (absent.isNotEmpty()) throw refused("The ${table.name} table has no column $absent.")
                return Table(table.rootPage, places, columns.filter { it.rowidAlias }.mapTo(HashSet()) { it.name })
            }
        }
    }

    companion object {
        /** The developer export format that this reader reads. */
        const val FORMAT: String = "nightjar-devexport/1"
        const val DATABASE_ENTRY: String = "recorder.sqlite"
        const val MANIFEST_ENTRY: String = "manifest.json"

        const val MAX_EVENTS: Int = 5_000_000
        const val MAX_GAPS: Int = 1_000_000
        const val MAX_SIMS: Int = 10_000
        const val MAX_ZIP_DATABASE_BYTES: Long = 512L * 1024 * 1024
        private const val MAX_MANIFEST_BYTES = 1024 * 1024
        private const val MAX_ZIP_ENTRIES = 10_000
        private const val MAX_SLOT = 15L
        private const val DEVICE_SLOT = -1
        private const val EVENTS = "events"
        private const val GAPS = "monitoring_gaps"
        private const val SIM_SLOTS = "sim_slots"
        private const val OLDER_APP = "It was made by an older app version that does not export the SIM slots and gaps. Export again."
        private val ZIP_MAGIC = byteArrayOf(0x50, 0x4B, 0x03, 0x04)

        private val EVENT_COLUMNS = listOf(
            "boot_id", "source", "seq", "ts_elapsed_ns", "ts_ms", "sim_id", "confidence", "backend", "type",
            "schema_version", "payload", "raw_refs", "cell_key",
        )
        private val GAP_COLUMNS = listOf("start_ms", "end_ms", "cause", "sim_id")

        private fun refused(reason: String) = SqliteFormatException("This is not a developer export that can be replayed. $reason")

        private fun missing(column: String) = SqliteFormatException("An event row has no $column.")

        /** A device-wide row always matches. No SIMs means all SIMs. */
        private fun matches(sim: Int, sims: Set<Int>): Boolean = sim < 0 || sims.isEmpty() || sim in sims

        private fun firstAfter(list: List<Entry>, after: EventPosition): Int {
            var low = 0
            var high = list.size
            while (low < high) {
                val mid = (low + high) ushr 1
                if (list[mid].position <= after) low = mid + 1 else high = mid
            }
            return low
        }

        /** Opens the export [file]: the export zip or its `recorder.sqlite`. */
        fun open(file: File): DevExportReader {
            val db = if (isZip(file)) SqliteFile.of(databaseOfZip(file)) else SqliteFile.open(file)
            return try {
                DevExportReader(db)
            } catch (e: IOException) {
                db.close()
                throw e
            }
        }

        /** True when [file] is a zip that holds the developer export database. */
        fun isDevExportZip(file: File): Boolean = isZip(file) && try {
            file.inputStream().use { input -> entryNames(input).contains(DATABASE_ENTRY) }
        } catch (_: IOException) {
            false
        }

        private fun isZip(file: File): Boolean = try {
            file.inputStream().use { input ->
                val head = ByteArray(ZIP_MAGIC.size)
                input.read(head) == head.size && head.contentEquals(ZIP_MAGIC)
            }
        } catch (_: IOException) {
            false
        }

        private fun entryNames(input: InputStream): Set<String> {
            val names = HashSet<String>()
            ZipInputStream(input.buffered()).use { zip ->
                while (names.size < MAX_ZIP_ENTRIES) {
                    val entry = zip.nextEntry ?: break
                    names += entry.name
                }
            }
            return names
        }

        /** The database entry of the export zip, after its manifest format is checked. */
        private fun databaseOfZip(file: File): ByteArray {
            var manifest: ByteArray? = null
            var database: ByteArray? = null
            file.inputStream().use { input ->
                ZipInputStream(input.buffered()).use { zip ->
                    var entries = 0
                    while (entries++ < MAX_ZIP_ENTRIES) {
                        val entry = zip.nextEntry ?: break
                        when (entry.name) {
                            MANIFEST_ENTRY -> manifest = readCapped(zip, MAX_MANIFEST_BYTES.toLong(), "The manifest")
                            DATABASE_ENTRY -> database = readCapped(
                                zip,
                                MAX_ZIP_DATABASE_BYTES,
                                "The database is too large to read from the zip. Unzip it and give $DATABASE_ENTRY. It",
                            )
                        }
                    }
                }
            }
            checkFormat(manifest ?: throw refused("The zip has no $MANIFEST_ENTRY."))
            return database ?: throw refused("The zip has no $DATABASE_ENTRY.")
        }

        private fun checkFormat(manifest: ByteArray) {
            val format = try {
                ((Json.parseToJsonElement(String(manifest, Charsets.UTF_8)) as? JsonObject)?.get("format") as? JsonPrimitive)?.content
            } catch (_: SerializationException) {
                null
            } catch (_: IllegalArgumentException) {
                null
            }
            if (format != FORMAT) throw refused("Its manifest format is ${format ?: "not readable"}; this reader reads $FORMAT.")
        }

        private fun readCapped(input: InputStream, cap: Long, what: String): ByteArray {
            val out = ByteArrayOutputStream()
            val buffer = ByteArray(BUFFER_BYTES)
            var total = 0L
            while (true) {
                val n = input.read(buffer)
                if (n < 0) break
                total += n
                if (total > cap) throw SqliteFormatException("$what is larger than $cap bytes.")
                out.write(buffer, 0, n)
            }
            return out.toByteArray()
        }

        private const val BUFFER_BYTES = 64 * 1024
    }
}

/**
 * The replay source of a developer export [file]: the phone's recorded event source over
 * [DevExportReader], for the whole export. The file is opened when the flow starts and closed when
 * it ends. A file that cannot be read ends the flow with a [ReplayException].
 */
class DevExportEventSource(private val file: File) : ReplaySource {
    override fun inputs(): Flow<ReplayInput> = flow {
        val reader = try {
            DevExportReader.open(file)
        } catch (e: IOException) {
            throw ReplayException("The developer export ${file.name} cannot be read: ${e.message}", e)
        }
        reader.use {
            try {
                emitAll(RecordedReplaySource(RecordedEventSource(it), WHOLE).inputs())
            } catch (e: IOException) {
                throw ReplayException("The developer export ${file.name} cannot be read: ${e.message}", e)
            }
        }
    }

    private companion object {
        val WHOLE = ReplayRange(0L, Long.MAX_VALUE)
    }
}
