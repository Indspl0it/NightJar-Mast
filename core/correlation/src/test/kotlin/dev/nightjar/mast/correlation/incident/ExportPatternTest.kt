package dev.nightjar.mast.correlation.incident

import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.core.api.model.detection.Finding
import dev.nightjar.mast.core.api.model.detection.Incident
import dev.nightjar.mast.core.api.model.detection.SignalClass
import dev.nightjar.mast.core.api.model.detection.Verdict
import dev.nightjar.mast.correlation.verdict.CELL_A
import dev.nightjar.mast.correlation.verdict.verdictFinding
import kotlinx.coroutines.test.runTest
import org.junit.Test
import java.time.ZoneOffset

/**
 * An export of three days of normal use held 602 incidents, 600 of them Info and 2 Suspicious. The groups
 * of that export are rebuilt here with synthetic towers. 345 held only corroboration signals and 230
 * only weak signals, so no medium or strong signal stood behind them. 25 held one medium signal and
 * 2 held a medium signal with a weak signal on the same cell.
 *
 * Now the 27 groups with a medium signal open the alert-level incidents, the 230 weak-only groups
 * open Info incidents (counted apart, and folded when they repeat on one tower), and the 345
 * corroboration-only groups open nothing.
 */
class ExportPatternTest {
    private val store = MemoryIncidentStore()
    // A fixed UTC zone: the fold of Info incidents is per local day, so the test must not depend on
    // the zone of the machine that runs it.
    private val manager = IncidentManager(store, testSelector, testClassify, TestWallClock(), zone = { ZoneOffset.UTC })

    private var nextGroup = 1L

    private fun tower(index: Int): String = "lte:001-01:${1000 + index}"

    private fun one(key: String, signalClass: SignalClass, minute: Int, cell: String? = null): Finding =
        verdictFinding(key = key, signalClass = signalClass, cell = cell, atNs = minute * 60_000_000_000L)

    private suspend fun feed(findings: List<Finding>, towerIndex: Int) {
        manager.onGroup(group(nextGroup++, findings, cluster = tower(towerIndex)))
    }

    /** True when a medium or strong signal stands behind the incident: it is an alert-level incident. */
    private fun Incident.isAlertLevel(): Boolean =
        signals.any { it.signalClass == SignalClass.MEDIUM || it.signalClass == SignalClass.STRONG }

    @Test
    fun theExportPatternGivesTwentySevenAlertLevelIncidentsAndSeparateInfoIncidents() = runTest {
        var minute = 0
        var tower = 0
        repeat(CORROBORATION_ONLY) { feed(listOf(one("pipeline_silence", SignalClass.CORROBORATION, minute++)), tower++) }
        repeat(WEAK_ONLY) { feed(listOf(one("no_neighbours", SignalClass.WEAK, minute++)), tower++) }
        repeat(MEDIUM_ONLY) { feed(listOf(one("no_service_good_signal", SignalClass.MEDIUM, minute++)), tower++) }
        repeat(MEDIUM_WITH_WEAK) {
            feed(
                listOf(
                    one("no_neighbours", SignalClass.WEAK, minute++, CELL_A),
                    one("no_service_good_signal", SignalClass.MEDIUM, minute++, CELL_A),
                ),
                tower++,
            )
        }

        // The incidents that a medium or strong signal opened are the same 27 as before: 25 of them
        // read Info and 2 read Worth a look.
        val alertLevel = store.all.filter { it.isAlertLevel() }
        assertThat(alertLevel).hasSize(MEDIUM_ONLY + MEDIUM_WITH_WEAK)
        assertThat(alertLevel.count { it.verdict == Verdict.INFO }).isEqualTo(MEDIUM_ONLY)
        assertThat(alertLevel.count { it.verdict == Verdict.WORTH_A_LOOK }).isEqualTo(MEDIUM_WITH_WEAK)
        // The weak-only groups open Info incidents, counted apart. Each one is on its own tower here.
        val infoOnly = store.all.filterNot { it.isAlertLevel() }
        assertThat(infoOnly).hasSize(WEAK_ONLY)
        assertThat(infoOnly.all { it.verdict == Verdict.INFO }).isTrue()
        // Corroboration alone opens nothing.
        assertThat(manager.heldBackGroupCount()).isEqualTo(CORROBORATION_ONLY.toLong())
        // Before the rule every one of these groups opened an incident of its own.
        assertThat(CORROBORATION_ONLY + WEAK_ONLY + MEDIUM_ONLY + MEDIUM_WITH_WEAK).isEqualTo(OLD_INCIDENTS)
    }

    @Test
    fun repeatedWeakGroupsOnOneTowerFoldIntoOneInfoIncident() = runTest {
        repeat(50) { feed(listOf(one("no_neighbours", SignalClass.WEAK, it)), towerIndex = 1) }

        val info = store.all.single()
        assertThat(info.verdict).isEqualTo(Verdict.INFO)
        assertThat(info.foldCount).isEqualTo(50)

        // A medium signal on the tower takes over the Info incident. The weak groups that follow
        // join it.
        feed(listOf(one("no_service_good_signal", SignalClass.MEDIUM, 60)), towerIndex = 1)
        feed(listOf(one("no_neighbours", SignalClass.WEAK, 65)), towerIndex = 1)

        val incident = store.all.single()
        assertThat(incident.foldCount).isEqualTo(52)
        assertThat(incident.isAlertLevel()).isTrue()
    }

    private companion object {
        const val CORROBORATION_ONLY = 345
        const val WEAK_ONLY = 230
        const val MEDIUM_ONLY = 25
        const val MEDIUM_WITH_WEAK = 2
        const val OLD_INCIDENTS = 602
    }
}
