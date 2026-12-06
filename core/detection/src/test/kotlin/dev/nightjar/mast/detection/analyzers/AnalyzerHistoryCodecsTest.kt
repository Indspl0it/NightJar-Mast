package dev.nightjar.mast.detection.analyzers

import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.detection.analyzers.crash_correlator.CrashCorrelatorAnalyzer
import dev.nightjar.mast.detection.analyzers.crash_correlator.CrashCorrelatorState
import dev.nightjar.mast.detection.analyzers.crash_correlator.EventKind
import dev.nightjar.mast.detection.analyzers.crash_correlator.RingEntry
import dev.nightjar.mast.detection.analyzers.location_inconsistent_cell.LocationInconsistentCellState
import dev.nightjar.mast.detection.analyzers.location_inconsistent_cell.TowerPlace
import dev.nightjar.mast.detection.analyzers.location_mismatch.LocationMismatchAnalyzer
import dev.nightjar.mast.detection.analyzers.location_mismatch.LocationMismatchState
import dev.nightjar.mast.detection.analyzers.lower_layer_loop.CellEvent
import dev.nightjar.mast.detection.analyzers.lower_layer_loop.LowerLayerLoopAnalyzer
import dev.nightjar.mast.detection.analyzers.lower_layer_loop.LowerLayerLoopState
import dev.nightjar.mast.detection.analyzers.lower_layer_loop.RsrpSample
import dev.nightjar.mast.detection.analyzers.lower_layer_loop.SiDay
import dev.nightjar.mast.detection.analyzers.positioning_disagreement.PositioningDisagreementState
import dev.nightjar.mast.detection.analyzers.short_lived_cell.Candidate
import dev.nightjar.mast.detection.analyzers.short_lived_cell.Place
import dev.nightjar.mast.detection.analyzers.short_lived_cell.PlaceNetwork
import dev.nightjar.mast.detection.analyzers.short_lived_cell.ShortLivedCellAnalyzer
import dev.nightjar.mast.detection.analyzers.short_lived_cell.ShortLivedCellState
import dev.nightjar.mast.detection.analyzers.sim_swap.SimSwapAnalyzer
import dev.nightjar.mast.detection.analyzers.sim_swap.SimSwapState
import dev.nightjar.mast.detection.analyzers.sim_swap.SlotRecord
import org.junit.Test
import java.util.Optional
import dev.nightjar.mast.detection.analyzers.location_inconsistent_cell.TowerId as PlaceTowerId
import dev.nightjar.mast.detection.analyzers.short_lived_cell.TowerId as CandidateTowerId

/**
 * The history of each of the five analyzers: what is kept, what is dropped as machine state, and
 * that bad bytes never throw. For each one the history bytes are a valid state, so reading them
 * again and exporting them again give the same bytes.
 */
class AnalyzerHistoryCodecsTest {
    private val garbage = byteArrayOf(9, 9, 9, 9)

    // Short-lived cell.

    @Test
    fun `short-lived cell keeps the places and drops the visit and the waiting towers`() {
        val analyzer = ShortLivedCellAnalyzer()
        val place = Place(
            key = "u09tv",
            firstWallMs = 1_000L,
            lastWallMs = 9_000L,
            visits = 6,
            lastFixNs = 777L,
            known = listOf(11L, 22L),
            candidates = listOf(Candidate(CandidateTowerId(3, "001", "01", 5L, 6L), 1L, 2L, 3L, 4L, 5L, 6)),
            networks = listOf(PlaceNetwork(1001, 1, 1_000L)),
            crowdedVisit = 2,
            servedVisit = 6,
        )
        val state = ShortLivedCellState(current = "u09tv", places = listOf(place, place.copy(key = "u09tw", lastFixNs = 900L)))
        val history = analyzer.exportHistory(state.encode())!!
        val back = ShortLivedCellState.decode(history)
        assertThat(back.current).isNull()
        assertThat(back.places.map { it.key }).containsExactly("u09tv", "u09tw").inOrder()
        for (kept in back.places) {
            assertThat(kept.candidates).isEmpty()
            assertThat(kept.lastFixNs).isEqualTo(0L)
            assertThat(kept.known).containsExactly(11L, 22L).inOrder()
            assertThat(kept.visits).isEqualTo(6)
            assertThat(kept.firstWallMs).isEqualTo(1_000L)
            assertThat(kept.lastWallMs).isEqualTo(9_000L)
            assertThat(kept.networks).containsExactly(PlaceNetwork(1001, 1, 1_000L))
            assertThat(kept.crowdedVisit).isEqualTo(2)
            assertThat(kept.servedVisit).isEqualTo(6)
        }
        assertThat(analyzer.importHistory(history)).isEqualTo(history)
        assertThat(analyzer.exportHistory(analyzer.importHistory(history)!!)).isEqualTo(history)
        assertThat(analyzer.historyVersion).isEqualTo(ShortLivedCellAnalyzer.HISTORY_VERSION)
    }

    @Test
    fun `short-lived cell gives no history for a new, empty or damaged state`() {
        val analyzer = ShortLivedCellAnalyzer()
        assertThat(analyzer.exportHistory(analyzer.initialState())).isNull()
        assertThat(analyzer.exportHistory(ByteArray(0))).isNull()
        assertThat(analyzer.exportHistory(garbage)).isNull()
        assertThat(analyzer.importHistory(garbage)).isNull()
        assertThat(analyzer.importHistory(ByteArray(0))).isNull()
    }

    // Lower-layer loop.

    @Test
    fun `lower-layer loop keeps the daily counts and drops every window`() {
        val analyzer = LowerLayerLoopAnalyzer()
        val days = mapOf("lte:001-01:1:256" to listOf(SiDay(19_000L, 5, 100L), SiDay(19_001L, 2, 50L)))
        val state = LowerLayerLoopState(
            cell = "lte:001-01:1:256",
            servingSinceNs = 5L,
            rsrp = listOf(RsrpSample(1L, 2L, "c", -90, false)),
            rach = listOf(CellEvent(1L, 2L, "c")),
            siDays = days,
            radioOff = true,
            lastLoopReportNs = 8L,
            lastEventNs = 5L,
            lastWallMs = 7L,
        )
        val history = analyzer.exportHistory(state.encode())!!
        val back = LowerLayerLoopState.decode(history)
        assertThat(back.siDays).isEqualTo(days)
        assertThat(back.cell).isEmpty()
        assertThat(back.rsrp).isEmpty()
        assertThat(back.rach).isEmpty()
        assertThat(back.radioOff).isFalse()
        assertThat(back.servingSinceNs).isEqualTo(LowerLayerLoopState.NONE)
        assertThat(back.lastLoopReportNs).isEqualTo(LowerLayerLoopState.NONE)
        assertThat(back.lastEventNs).isEqualTo(LowerLayerLoopState.NONE)
        assertThat(back.lastWallMs).isEqualTo(0L)
        assertThat(analyzer.importHistory(history)).isEqualTo(history)
    }

    @Test
    fun `lower-layer loop gives no history without daily counts or for damaged bytes`() {
        val analyzer = LowerLayerLoopAnalyzer()
        assertThat(analyzer.exportHistory(LowerLayerLoopState(cell = "c", lastEventNs = 3L).encode())).isNull()
        assertThat(analyzer.exportHistory(garbage)).isNull()
        assertThat(analyzer.importHistory(garbage)).isNull()
        assertThat(analyzer.importHistory(ByteArray(0))).isNull()
    }

    // Location mismatch.

    private fun towerMemory(): LocationInconsistentCellState = LocationInconsistentCellState(
        firstEventNs = 5L,
        lastFlightNs = 6L,
        flightNow = true,
        serving = PlaceTowerId(3, "001", "01", 5L, 6L),
        servingSeq = 4L,
        servingAtNs = 99L,
        places = listOf(
            TowerPlace(PlaceTowerId(3, "001", "01", 5L, 6L), 100, 200, 3, lastSeenNs = 999L, reportedNs = 888L),
            TowerPlace(PlaceTowerId(3, "001", "01", 5L, 7L), 1, 2, 1, lastSeenNs = 50L, reportedNs = LocationInconsistentCellState.NONE),
        ),
    )

    @Test
    fun `location mismatch keeps the tower places and drops the rest of both memories`() {
        val analyzer = LocationMismatchAnalyzer()
        val state = LocationMismatchState(towerMemory().encode(), PositioningDisagreementState().encode())
        val history = analyzer.exportHistory(state.encode())!!
        val back = LocationMismatchState.decode(history)!!
        val tower = LocationInconsistentCellState.decode(back.tower)
        // The places keep the order of the last time that each was seen: the place seen first goes first.
        assertThat(tower.ageBased).isTrue()
        assertThat(tower.places.map { it.tower }).containsExactly(PlaceTowerId(3, "001", "01", 5L, 7L), PlaceTowerId(3, "001", "01", 5L, 6L)).inOrder()
        assertThat(tower.places.map { it.latE7 }).containsExactly(1, 100).inOrder()
        assertThat(tower.places.map { it.fixes }).containsExactly(1, 3).inOrder()
        // The time of the last sighting becomes the place in that order. A place that was never
        // reported stays never reported. A report becomes its age (here 111 ns, rounded down to
        // whole units of 5 minutes, so 0).
        assertThat(tower.places.map { it.lastSeenNs }).containsExactly(0L, 1L).inOrder()
        assertThat(tower.places.map { it.reportedNs }).containsExactly(LocationInconsistentCellState.NONE, 0L).inOrder()
        assertThat(tower.serving).isNull()
        assertThat(tower.firstEventNs).isEqualTo(LocationInconsistentCellState.NONE)
        assertThat(tower.flightNow).isFalse()
        assertThat(back.position).isEqualTo(PositioningDisagreementState().encode())
        assertThat(analyzer.importHistory(history)).isEqualTo(history)
    }

    @Test
    fun `location mismatch gives no history without places or for damaged bytes`() {
        val analyzer = LocationMismatchAnalyzer()
        assertThat(analyzer.exportHistory(analyzer.initialState())).isNull()
        assertThat(analyzer.exportHistory(garbage)).isNull()
        assertThat(analyzer.importHistory(garbage)).isNull()
        val brokenTower = LocationMismatchState(garbage, PositioningDisagreementState().encode()).encode()
        assertThat(analyzer.exportHistory(brokenTower)).isNull()
    }

    // SIM swap.

    @Test
    fun `sim swap keeps the hashes of each slot and drops the outage times`() {
        val analyzer = SimSwapAnalyzer()
        val state = SimSwapState(
            listOf(
                SlotRecord(0, "aa", "bb", outageStartNs = 5L, longOutageEndNs = 6L, changeSeq = 7L, changeAtNs = 8L, lastNs = 9L),
                SlotRecord(1, outageStartNs = 5L, lastNs = 9L),
                SlotRecord(2, iccidHash = "cc"),
            ),
        )
        val history = analyzer.exportHistory(state.encode())!!
        val back = SimSwapState.decode(history)
        assertThat(back.slots.map { it.slot }).containsExactly(0, 2).inOrder()
        assertThat(back.slot(0)).isEqualTo(SlotRecord(0, "aa", "bb"))
        assertThat(back.slot(2)).isEqualTo(SlotRecord(2, "cc", null))
        assertThat(analyzer.importHistory(history)).isEqualTo(history)
    }

    @Test
    fun `sim swap gives no history without a hash or for damaged bytes`() {
        val analyzer = SimSwapAnalyzer()
        assertThat(analyzer.exportHistory(analyzer.initialState())).isNull()
        assertThat(analyzer.exportHistory(SimSwapState(listOf(SlotRecord(0, outageStartNs = 5L))).encode())).isNull()
        assertThat(analyzer.exportHistory(garbage)).isNull()
        assertThat(analyzer.importHistory(garbage)).isNull()
    }

    // Crash correlator.

    @Test
    fun `crash correlator keeps the modem build and drops the ring and the restarts`() {
        val analyzer = CrashCorrelatorAnalyzer(Optional.empty())
        val state = CrashCorrelatorState(
            ring = listOf(RingEntry(1L, 2L, EventKind.CELL, true)),
            ringOverflow = 4L,
            baseband = "MPSS.TH.5.0",
            lastCrashId = 3L,
            lastEventNs = 10L,
        )
        val history = analyzer.exportHistory(state.encode())!!
        val back = CrashCorrelatorState.decode(history)
        assertThat(back.baseband).isEqualTo("MPSS.TH.5.0")
        assertThat(back.ring).isEmpty()
        assertThat(back.lastCrashId).isEqualTo(0L)
        assertThat(back.lastEventNs).isEqualTo(CrashCorrelatorState.NONE)
        assertThat(analyzer.importHistory(history)).isEqualTo(history)
    }

    @Test
    fun `crash correlator gives no history without a modem build or for damaged bytes`() {
        val analyzer = CrashCorrelatorAnalyzer(Optional.empty())
        assertThat(analyzer.exportHistory(analyzer.initialState())).isNull()
        assertThat(analyzer.exportHistory(garbage)).isNull()
        assertThat(analyzer.importHistory(garbage)).isNull()
        assertThat(analyzer.importHistory(ByteArray(0))).isNull()
    }
}
