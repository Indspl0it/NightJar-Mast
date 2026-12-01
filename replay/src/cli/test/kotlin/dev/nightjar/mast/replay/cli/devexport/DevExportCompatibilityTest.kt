package dev.nightjar.mast.replay.cli.devexport

import com.google.common.truth.Truth.assertThat
import com.google.common.truth.Truth.assertWithMessage
import dev.nightjar.mast.core.api.fixtures.FixtureReader
import dev.nightjar.mast.recorder.events.EventRowMapper
import dev.nightjar.mast.recorder.events.RecordedEvent
import dev.nightjar.mast.recorder.replay.source.EventPosition
import dev.nightjar.mast.recorder.replay.source.RecordedBoot
import dev.nightjar.mast.recorder.replay.source.RecordedEventReader
import dev.nightjar.mast.recorder.replay.source.RecordedEventSource
import dev.nightjar.mast.recorder.replay.source.RecordedGap
import dev.nightjar.mast.recorder.replay.source.ReplayRange
import dev.nightjar.mast.replay.cli.ReplayCli
import dev.nightjar.mast.replay.engine.AnalyzerPin
import dev.nightjar.mast.replay.engine.RecordedReplaySource
import dev.nightjar.mast.replay.engine.ReplayEngine
import dev.nightjar.mast.replay.engine.ReplayException
import dev.nightjar.mast.replay.engine.ReplayParts
import dev.nightjar.mast.replay.engine.ReplayResult
import dev.nightjar.mast.replay.engine.ReplaySelection
import dev.nightjar.mast.replay.engine.appParts
import dev.nightjar.mast.replay.engine.assetRoots
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import nightjar.contract.v1.NormalizedEvent
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/**
 * A developer export replays on a PC to the same findings as on the phone.
 *
 * Each fixture is "exported": its events become recorder rows (the recorder's own row mapper),
 * written into the tables of the developer export database, with the SIM slots and a monitoring
 * gap. The phone side replays the same rows through the phone's recorded event source over an
 * in-memory store; the PC side replays the database file through the `:replay` reader. The
 * findings, incidents and counts must be equal.
 */
class DevExportCompatibilityTest {
    @get:Rule
    val folder = TemporaryFolder()

    /** A fixture input with the parts and selection that it replays with. */
    private class Input(val name: String, val file: File, val parts: ReplayParts, val selection: ReplaySelection)

    private val inputs: List<Input> by lazy { corpusInputs() + setInputs(TRAVEL) + setInputs(TWO_G) }

    private fun corpusInputs(): List<Input> {
        val parts = appParts()
        val index = Json.parseToJsonElement(File(CORPUS, "index.json").readText()) as JsonObject
        return (index["fixtures"] as JsonArray).map { element ->
            val file = File(CORPUS, ((element as JsonObject)["file"] as JsonPrimitive).content)
            Input("corpus/${file.name}", file, parts, ReplaySelection())
        }
    }

    private fun setInputs(dir: File): List<Input> {
        val index = Json.parseToJsonElement(File(dir, "index.json").readText()) as JsonObject
        val analyzers = (index["analyzers"] as JsonArray).map { AnalyzerPin.parse((it as JsonPrimitive).content) }
        val parts = ReplayParts.fromDirectories(assetRoots + File(dir, "assets"))
        val selection = ReplaySelection(analyzers = analyzers)
        return (index["fixtures"] as JsonArray).map { element ->
            val file = File(dir, ((element as JsonObject)["file"] as JsonPrimitive).content)
            Input("${dir.name}/${file.name}", file, parts, selection)
        }
    }

    private fun events(file: File): List<NormalizedEvent> = FixtureReader.parseEvents(file.readText(), file.name).events

    // The recorder rows of the events of each boot, as the phone stores them.
    private fun rows(boots: List<Pair<String, List<NormalizedEvent>>>): List<RecordedEvent> =
        boots.flatMap { (bootId, events) -> events.map { EventRowMapper.map(it, bootId, null, 0L) } }

    /** A monitoring gap of SIM 0 at the wall time of the middle row. */
    private fun gapOf(rows: List<RecordedEvent>): RecordedGap {
        val middle = rows.getOrNull(rows.size / 2)?.tsMs ?: 0L
        return RecordedGap(startMs = middle, endMs = middle + 1_000L, cause = "bridge_down", sim = 0)
    }

    private fun simIdOf(slot: Int): Long? = if (slot < 0) null else SIM_ROW_BASE + slot

    /** Writes the developer export database of [rows] and [gaps]; SIM row ids are 100 + slot. */
    private fun export(
        rows: List<RecordedEvent>,
        gaps: List<RecordedGap>,
        extraEvents: List<List<Any?>> = emptyList(),
        withSimSlots: Boolean = true,
        extraSlots: List<Pair<Long, Long?>> = emptyList(),
        withEmergencyColumn: Boolean = false,
    ): File {
        val file = File(folder.root, "recorder-${System.nanoTime()}.sqlite")
        val eventRows = rows.map { row ->
            listOf<Any?>(
                null, row.bootId, row.source.toLong(), row.seq, row.tsElapsedNs, row.tsMs, simIdOf(row.sim),
                row.confidence.toLong(), row.backend, row.type.toLong(), row.schemaVersion.toLong(),
                row.payload.toByteArray(), row.rawRefs?.toByteArray(), null, row.cellKey,
            ) + if (withEmergencyColumn) listOf<Any?>(1L) else emptyList()
        } + extraEvents
        val eventsSql = if (withEmergencyColumn) EVENTS_SQL_WITH_EMERGENCY else EVENTS_SQL
        val slots = (rows.map { it.sim }.filter { it >= 0 }.toSet().map { (SIM_ROW_BASE + it) to it.toLong() } + extraSlots)
            .distinctBy { it.first }
        val gapRows = gaps.map { gap -> listOf<Any?>(null, gap.startMs, gap.endMs, gap.cause, gap.sim?.let(::simIdOf), null) }
        val tables = buildList {
            add(SqliteTestWriter.Table("events", eventsSql, eventRows.mapIndexed { i, v -> (i + 1L) to v }))
            add(SqliteTestWriter.Table("monitoring_gaps", GAPS_SQL, gapRows.mapIndexed { i, v -> (i + 1L) to v }))
            if (withSimSlots) add(SqliteTestWriter.Table("sim_slots", SLOTS_SQL, slots.map { (id, slot) -> id to listOf(null, slot) }))
        }
        SqliteTestWriter.write(file, tables)
        return file
    }

    private fun zipOf(database: File, format: String = DevExportReader.FORMAT): File {
        val zip = File(folder.root, "export-${System.nanoTime()}.zip")
        ZipOutputStream(zip.outputStream()).use { out ->
            out.putNextEntry(ZipEntry(DevExportReader.MANIFEST_ENTRY))
            out.write("""{"format": "$format", "masked": true}""".toByteArray())
            out.closeEntry()
            out.putNextEntry(ZipEntry(DevExportReader.DATABASE_ENTRY))
            database.inputStream().use { it.copyTo(out) }
            out.closeEntry()
        }
        return zip
    }

    private suspend fun phone(input: Input, rows: List<RecordedEvent>, gaps: List<RecordedGap>): ReplayResult {
        val source = RecordedReplaySource(RecordedEventSource(MemoryStore(rows, gaps)), WHOLE)
        return ReplayEngine(input.parts).run(source, input.selection)
    }

    private suspend fun pc(input: Input, file: File): ReplayResult =
        ReplayEngine(input.parts).run(DevExportEventSource(file), input.selection)

    private fun assertSame(name: String, pc: ReplayResult, phone: ReplayResult) {
        assertWithMessage("$name: findings").that(pc.findings).isEqualTo(phone.findings)
        assertWithMessage("$name: incidents").that(pc.incidents).isEqualTo(phone.incidents)
        assertWithMessage("$name: counts").that(pc.stats).isEqualTo(phone.stats)
        assertWithMessage("$name: every event replays").that(pc.stats.eventsReplayed).isGreaterThan(0L)
        assertWithMessage("$name: no undecodable row").that(pc.stats.eventsUndecodable).isEqualTo(0L)
    }

    @Test
    fun `every fixture export replays on a PC to the same findings as on the phone`() = runTest {
        var findings = 0
        for (input in inputs) {
            val rows = rows(listOf("boot-a" to events(input.file)))
            val gaps = listOf(gapOf(rows))
            val pc = pc(input, export(rows, gaps))

            assertSame(input.name, pc, phone(input, rows, gaps))
            assertWithMessage("${input.name}: the gap").that(pc.stats.gaps).isEqualTo(1L)
            findings += pc.findings.size
        }
        // The fixtures must make findings, or the comparison proves nothing.
        assertThat(findings).isGreaterThan(0)
    }

    @Test
    fun `an export of two boots replays the boots in order, as on the phone`() = runTest {
        val sets = inputs.filter { it.name.startsWith("${TWO_G.name}/") }
        val input = sets.first()
        val rows = rows(listOf("boot-b" to events(sets.last().file), "boot-a" to events(input.file)))
        val gaps = listOf(gapOf(rows))

        val pc = pc(input, export(rows, gaps))

        assertSame("two boots", pc, phone(input, rows, gaps))
    }

    @Test
    fun `the export zip replays the same as its database`() = runTest {
        val input = inputs.first { it.name.startsWith("${TRAVEL.name}/") }
        val rows = rows(listOf("boot-a" to events(input.file)))
        val database = export(rows, listOf(gapOf(rows)))

        val fromZip = pc(input, zipOf(database))

        assertSame("zip", fromZip, pc(input, database))
        assertThat(DevExportReader.isDevExportZip(zipOf(database))).isTrue()
    }

    @Test
    fun `an event of a SIM with no slot is left out and counted, as on the phone`() = runTest {
        val input = inputs.first()
        val rows = rows(listOf("boot-a" to events(input.file)))
        val template = rows.first()
        fun stray(simId: Long, seq: Long) = listOf<Any?>(
            null, template.bootId, template.source.toLong(), seq, template.tsElapsedNs, template.tsMs, simId,
            template.confidence.toLong(), template.backend, template.type.toLong(), template.schemaVersion.toLong(),
            template.payload.toByteArray(), null, null, null,
        )
        // SIM row 150 has no slot now (removed); SIM row 151 is not in the slot table at all.
        val file = export(
            rows,
            emptyList(),
            extraEvents = listOf(stray(150, 900_001), stray(151, 900_002)),
            extraSlots = listOf(150L to null),
        )

        DevExportReader.open(file).use { reader ->
            val all = RecordedEventSource(reader).replay(WHOLE).toList()
            assertThat(all.size).isEqualTo(rows.size)
            assertThat(reader.unplacedRows).isEqualTo(2L)
        }
        assertSame("unplaced", pc(input, file), phone(input, rows, emptyList()))
    }

    @Test
    fun `an export of a store that still has the old emergency column replays the same`() = runTest {
        val input = inputs.first { it.name.startsWith("${TRAVEL.name}/") }
        val rows = rows(listOf("boot-a" to events(input.file)))
        val gaps = listOf(gapOf(rows))

        // The old column is read past: its value never reaches the replay.
        val pc = pc(input, export(rows, gaps, withEmergencyColumn = true))

        assertSame("old emergency column", pc, phone(input, rows, gaps))
    }

    @Test
    fun `an export of an older app or of another format is refused with a reason`() = runTest {
        val input = inputs.first()
        val rows = rows(listOf("boot-a" to events(input.file)))
        val old = export(rows, emptyList(), withSimSlots = false)

        val oldError = runCatching { DevExportEventSource(old).inputs().toList() }.exceptionOrNull()
        val formatError = runCatching { DevExportEventSource(zipOf(export(rows, emptyList()), "other/9")).inputs().toList() }
            .exceptionOrNull()
        val garbage = folder.newFile("broken.sqlite").apply { writeText("not a database") }
        val garbageError = runCatching { DevExportEventSource(garbage).inputs().toList() }.exceptionOrNull()

        assertThat(oldError).isInstanceOf(ReplayException::class.java)
        assertThat(oldError?.message).contains("older app")
        assertThat(formatError).isInstanceOf(ReplayException::class.java)
        assertThat(formatError?.message).contains("other/9")
        assertThat(garbageError).isInstanceOf(ReplayException::class.java)
    }

    @Test
    fun `the command line takes a recorder database as a developer export`() {
        assertThat(ReplayCli.inputKind("recorder.sqlite")).isEqualTo(ReplayCli.InputKind.DEVEXPORT)
        assertThat(ReplayCli.inputKind("export.zip")).isEqualTo(ReplayCli.InputKind.BUNDLE)
    }

    /** The phone's store, in memory: the store reader rules of the on-phone replay. */
    private class MemoryStore(private val rows: List<RecordedEvent>, private val gaps: List<RecordedGap>) : RecordedEventReader {
        private fun matches(row: RecordedEvent, fromMs: Long, toMs: Long, sims: Set<Int>) =
            row.tsMs >= fromMs && row.tsMs < toMs && (row.sim < 0 || sims.isEmpty() || row.sim in sims)

        override suspend fun boots(fromMs: Long, toMs: Long, sims: Set<Int>): List<RecordedBoot> =
            rows.filter { matches(it, fromMs, toMs, sims) }.groupBy { it.bootId }.map { (id, list) -> RecordedBoot(id, list.minOf { it.tsMs }) }

        override suspend fun events(
            bootId: String,
            fromMs: Long,
            toMs: Long,
            sims: Set<Int>,
            after: EventPosition?,
            limit: Int,
        ): List<RecordedEvent> = rows
            .filter { it.bootId == bootId && matches(it, fromMs, toMs, sims) && (after == null || EventPosition.of(it) > after) }
            .sortedBy { EventPosition.of(it) }
            .take(limit)

        override suspend fun gaps(fromMs: Long, toMs: Long): List<RecordedGap> = gaps
    }

    private companion object {
        val CORPUS = File("src/test/resources/corpus/feas")
        val TRAVEL = File("src/test/resources/fixtures/travel")
        val TWO_G = File("src/test/resources/fixtures/two_g_presence")
        val WHOLE = ReplayRange(0L, Long.MAX_VALUE)
        const val SIM_ROW_BASE = 100L

        // The store's table texts (Room), as the export copies them.
        const val EVENTS_SQL = "CREATE TABLE `events` (`id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, " +
            "`boot_id` TEXT NOT NULL, `source` INTEGER NOT NULL, `seq` INTEGER NOT NULL, `ts_elapsed_ns` INTEGER NOT NULL, " +
            "`ts_ms` INTEGER NOT NULL, `sim_id` INTEGER, `confidence` INTEGER NOT NULL, `backend` TEXT NOT NULL, " +
            "`type` INTEGER NOT NULL, `schema_version` INTEGER NOT NULL, `payload` BLOB NOT NULL, `raw_refs` BLOB, " +
            "`qdb_ref` TEXT, `cell_key` TEXT, " +
            "FOREIGN KEY(`sim_id`) REFERENCES `sims`(`id`) ON UPDATE NO ACTION ON DELETE NO ACTION )"

        // The events table of a store of schema version 3, which still had the emergency column.
        const val EVENTS_SQL_WITH_EMERGENCY = "CREATE TABLE `events` (`id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, " +
            "`boot_id` TEXT NOT NULL, `source` INTEGER NOT NULL, `seq` INTEGER NOT NULL, `ts_elapsed_ns` INTEGER NOT NULL, " +
            "`ts_ms` INTEGER NOT NULL, `sim_id` INTEGER, `confidence` INTEGER NOT NULL, `backend` TEXT NOT NULL, " +
            "`type` INTEGER NOT NULL, `schema_version` INTEGER NOT NULL, `payload` BLOB NOT NULL, `raw_refs` BLOB, " +
            "`qdb_ref` TEXT, `cell_key` TEXT, `emergency` INTEGER NOT NULL DEFAULT 0, " +
            "FOREIGN KEY(`sim_id`) REFERENCES `sims`(`id`) ON UPDATE NO ACTION ON DELETE NO ACTION )"
        const val GAPS_SQL = "CREATE TABLE `monitoring_gaps` (`id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, " +
            "`start_ms` INTEGER NOT NULL, `end_ms` INTEGER, `cause` TEXT NOT NULL, `sim_id` INTEGER, `event_id` INTEGER)"
        const val SLOTS_SQL = "CREATE TABLE `sim_slots` (`id` INTEGER PRIMARY KEY NOT NULL, `slot` INTEGER)"
    }
}
