package dev.nightjar.mast.app.wiring.readers

import com.google.common.truth.Truth.assertWithMessage
import java.io.File
import org.junit.Test

/**
 * Every table that the SQL of a store class touches must be in the table list of each reader that
 * calls the class. The test reads the store sources, so a new query on a new table fails here and
 * not as a screen that never refreshes.
 */
class ReadTablesCoverageTest {
    private val storeRoot: File = listOf("../core/store/src/main/kotlin", "core/store/src/main/kotlin")
        .map(::File)
        .first { it.isDirectory }

    private fun sources(vararg names: String): List<File> {
        val all = storeRoot.walkTopDown().filter { it.isFile && it.extension == "kt" }.toList()
        return names.map { name -> all.single { it.name == name } }
    }

    /** The names in `tableName = "..."` of every entity in the store. */
    private val known: Set<String> by lazy {
        storeRoot.walkTopDown().filter { it.isFile && it.extension == "kt" }
            .flatMap { TABLE_NAME.findAll(it.readText()).map { m -> m.groupValues[1] } }
            .toSet()
    }

    private fun tablesOf(vararg names: String): Set<String> =
        sources(*names).flatMap { SQL_TABLE.findAll(it.readText()).map { m -> m.groupValues[1] } }.toSet() intersect known

    private fun check(reader: String, list: Set<String>, excluded: Set<String>, vararg files: String) {
        val missing = tablesOf(*files) - list - excluded
        assertWithMessage("$reader does not watch these tables that its store classes read: $missing")
            .that(missing).isEmpty()
    }

    @Test
    fun theIncidentReadersWatchEveryIncidentTable() {
        // Event rows are written for every event; an incident row changes with the same commit.
        check("incident", ReadTables.INCIDENT, setOf("events"), "RoomIncidentStore.kt", "RoomIncidentDao.kt")
    }

    @Test
    fun theJournalReadersWatchTheJournalAndBackups() {
        check("journal", ReadTables.JOURNAL, emptySet(), "RoomJournalDao.kt", "RoomBackupDao.kt")
    }

    @Test
    fun theSampleReadersWatchTheSampleTables() {
        // Neighbour lists are not read by these readers.
        val excluded = setOf("neighbour_reports", "sib_neighbour_lists")
        check("samples", ReadTables.SAMPLES, excluded, "RoomSampleStore.kt", "RoomSampleDao.kt")
    }

    @Test
    fun theCellAndTowerReadersWatchTheirTables() {
        check("cells", ReadTables.CELLS, emptySet(), "RoomCellStore.kt", "RoomCellDao.kt")
        check("towers", ReadTables.TOWERS, emptySet(), "RoomTowerStore.kt", "RoomTowerDao.kt")
    }

    @Test
    fun theTimelineWatchesTheArrivalTable() {
        check("timeline", ReadTables.TIMELINE, emptySet(), "ArrivalEntities.kt")
    }

    @Test
    fun theWeekWatchesSamplesIncidentsAndCells() {
        assertWithMessage("week").that(ReadTables.WEEK)
            .containsAtLeastElementsIn(ReadTables.SAMPLES + ReadTables.INCIDENT + ReadTables.CELLS)
    }

    @Test
    fun theRadioSampleHistoryWatchesTheSampleAndRollupTables() {
        // sims is read only by the retention purge, which lists the SIMs to delete per SIM.
        check("signal history", ReadTables.RADIO_SAMPLES, setOf("net_type_spans", "neighbour_reports", "sib_neighbour_lists", "sims"), "RoomSampleStore.kt", "RoomSampleDao.kt")
    }

    @Test
    fun theBaselineBannerWatchesTheBaselineTables() {
        check("learning banner", ReadTables.BASELINES, emptySet(), "RoomBaselineDao.kt")
    }

    @Test
    fun theRateChartReadsAgainOnlyForGaps() {
        assertWithMessage("rate chart").that(ReadTables.RATE_DAY).containsExactly("monitoring_gaps")
    }

    private companion object {
        val TABLE_NAME = Regex("""tableName\s*=\s*"([a-z_]+)"""")
        val SQL_TABLE = Regex("""\b(?:FROM|JOIN|INTO|UPDATE)\s+`?([a-z_]+)""")
    }
}
