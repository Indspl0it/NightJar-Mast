package dev.nightjar.mast.baseline.store

import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.baseline.stats.AddResult
import dev.nightjar.mast.baseline.stats.BaselineKey
import dev.nightjar.mast.baseline.stats.BinCodec
import dev.nightjar.mast.baseline.stats.TestKeys
import dev.nightjar.mast.baseline.stats.TestTimes.HOUR
import dev.nightjar.mast.baseline.stats.TestTimes.MINUTE
import dev.nightjar.mast.baseline.stats.TestTimes.T0
import dev.nightjar.mast.core.api.model.detection.IncidentId
import dev.nightjar.mast.core.api.model.detection.Verdict
import kotlinx.coroutines.test.runTest
import org.junit.Test

class OutlierGateTest {

    private val h = StoreHarness()
    private val store = h.store
    private val at = T0 + 10 * HOUR
    private val one = IncidentId(1L)
    private val two = IncidentId(2L)

    private fun countIn(key: BaselineKey): Long =
        h.stats.savedBins(key).sumOf { saved -> checkNotNull(BinCodec.decode(saved.data)).counts.sum() }

    @Test
    fun `samples of a SIM with an open incident are held and never reach a bin`() {
        assertThat(store.incidentOpened(SIM_A, one)).isEqualTo(OpenResult.OPENED)

        assertThat(store.addCount(rereadsA, at)).isEqualTo(RecordResult.Held)
        assertThat(store.addExposure(rereadsA, at, at + 10 * MINUTE)).isEqualTo(RecordResult.Held)
        assertThat(store.addTrials(TestKeys.exposure, at, 1L, 2L)).isEqualTo(RecordResult.Held)

        assertThat(h.stats.keys()).isEmpty()
        assertThat(store.counters().gate.held).isEqualTo(3)
    }

    @Test
    fun `a close as information only folds the held samples in`() {
        store.incidentOpened(SIM_A, one)
        store.addCount(rereadsA, at, 5L)

        val result = store.incidentClosed(SIM_A, one, Verdict.INFO)

        assertThat(result).isEqualTo(CloseResult.Closed(folded = 1, discarded = 0, stillHeld = 0))
        assertThat(countIn(rereadsA)).isEqualTo(5L)
        assertThat(store.counters().gate.heldFolded).isEqualTo(1L)
    }

    @Test
    fun `a close with a higher verdict discards the held samples`() {
        for ((id, verdict) in listOf(one to Verdict.WORTH_A_LOOK, two to Verdict.LIKELY_ATTACK)) {
            store.incidentOpened(SIM_A, id)
            store.addCount(rereadsA, at, 5L)

            val result = store.incidentClosed(SIM_A, id, verdict)

            assertThat(result).isEqualTo(CloseResult.Closed(folded = 0, discarded = 1, stillHeld = 0))
        }
        assertThat(h.stats.keys()).isEmpty()
        assertThat(store.counters().gate.heldDiscarded).isEqualTo(2L)
    }

    @Test
    fun `a close with an unknown verdict discards the held samples`() {
        store.incidentOpened(SIM_A, one)
        store.addCount(rereadsA, at)

        val result = store.incidentClosed(SIM_A, one, verdict = null)

        assertThat(result).isEqualTo(CloseResult.Closed(folded = 0, discarded = 1, stillHeld = 0))
        assertThat(h.stats.keys()).isEmpty()
    }

    @Test
    fun `a sample that two incidents cover folds in only when both close as information only`() {
        store.incidentOpened(SIM_A, one)
        store.incidentOpened(SIM_A, two)
        store.addCount(rereadsA, at, 3L)

        assertThat(store.incidentClosed(SIM_A, one, Verdict.INFO))
            .isEqualTo(CloseResult.Closed(folded = 0, discarded = 0, stillHeld = 1))
        assertThat(h.stats.keys()).isEmpty()

        assertThat(store.incidentClosed(SIM_A, two, Verdict.INFO))
            .isEqualTo(CloseResult.Closed(folded = 1, discarded = 0, stillHeld = 0))
        assertThat(countIn(rereadsA)).isEqualTo(3L)
    }

    @Test
    fun `a sample that two incidents cover is discarded when one of them is not information only`() {
        store.incidentOpened(SIM_A, one)
        store.incidentOpened(SIM_A, two)
        store.addCount(rereadsA, at, 3L)

        store.incidentClosed(SIM_A, one, Verdict.INFO)
        val result = store.incidentClosed(SIM_A, two, Verdict.LIKELY_ATTACK)

        assertThat(result).isEqualTo(CloseResult.Closed(folded = 0, discarded = 1, stillHeld = 0))
        assertThat(h.stats.keys()).isEmpty()
    }

    @Test
    fun `a sample waits only for the incidents open when it came in`() {
        store.incidentOpened(SIM_A, one)
        store.addCount(rereadsA, at, 1L)
        store.incidentOpened(SIM_A, two)
        store.addCount(rereadsA, at, 10L)

        store.incidentClosed(SIM_A, one, Verdict.INFO)
        assertThat(countIn(rereadsA)).isEqualTo(1L)

        store.incidentClosed(SIM_A, two, Verdict.WORTH_A_LOOK)
        assertThat(countIn(rereadsA)).isEqualTo(1L)
    }

    @Test
    fun `samples of another SIM go in at once`() {
        store.incidentOpened(SIM_A, one)

        assertThat(store.addCount(rereadsB, at)).isEqualTo(RecordResult.Applied(AddResult.ACCEPTED))
        assertThat(h.stats.keys()).containsExactly(rereadsB)
    }

    @Test
    fun `samples after the close go in at once`() {
        store.incidentOpened(SIM_A, one)
        store.incidentClosed(SIM_A, one, Verdict.LIKELY_ATTACK)

        assertThat(store.addCount(rereadsA, at)).isEqualTo(RecordResult.Applied(AddResult.ACCEPTED))
    }

    @Test
    fun `a sample that is not valid goes to the statistics at once and is counted there`() {
        store.incidentOpened(SIM_A, one)

        assertThat(store.addCount(rereadsA, at, -1L)).isEqualTo(RecordResult.Applied(AddResult.DROPPED_INVALID))
        assertThat(store.addExposure(rereadsA, at, at)).isEqualTo(RecordResult.Applied(AddResult.DROPPED_INVALID))
        assertThat(store.addTrials(TestKeys.exposure, at, 3L, 2L))
            .isEqualTo(RecordResult.Applied(AddResult.DROPPED_INVALID))
        assertThat(store.addCount(TestKeys.exposure, at)).isEqualTo(RecordResult.Applied(AddResult.DROPPED_INVALID))
        assertThat(h.stats.counters().droppedInvalid).isEqualTo(4L)
        assertThat(store.counters().gate.held).isEqualTo(0)
    }

    @Test
    fun `an open of an incident that is open already changes nothing`() {
        store.incidentOpened(SIM_A, one)

        assertThat(store.incidentOpened(SIM_A, one)).isEqualTo(OpenResult.ALREADY_OPEN)
        assertThat(store.counters().gate.openIncidents).isEqualTo(1)
    }

    @Test
    fun `a close of an incident that is not open changes nothing`() {
        store.incidentOpened(SIM_A, one)
        store.addCount(rereadsA, at)

        assertThat(store.incidentClosed(SIM_A, two, Verdict.INFO)).isEqualTo(CloseResult.NotOpen)
        assertThat(store.incidentClosed(SIM_B, one, Verdict.INFO)).isEqualTo(CloseResult.NotOpen)
        assertThat(store.counters().gate.held).isEqualTo(1)
    }

    @Test
    fun `a full held queue drops the oldest sample and counts it`() {
        val small = StoreHarness(storeConfig = BaselineStoreConfig(maxHeldSamples = 2))
        small.store.incidentOpened(SIM_A, one)
        small.store.addCount(rereadsA, at, 1L)
        small.store.addCount(rereadsA, at, 10L)
        small.store.addCount(rereadsA, at, 100L)

        assertThat(small.store.counters().gate.heldDropped).isEqualTo(1L)
        assertThat(small.store.incidentClosed(SIM_A, one, Verdict.INFO))
            .isEqualTo(CloseResult.Closed(folded = 2, discarded = 0, stillHeld = 0))
        val total = small.stats.savedBins(rereadsA).sumOf { checkNotNull(BinCodec.decode(it.data)).counts.sum() }
        assertThat(total).isEqualTo(110L)
    }

    @Test
    fun `too many open incidents remove the oldest one and discard its samples`() {
        val small = StoreHarness(storeConfig = BaselineStoreConfig(maxOpenIncidents = 1))
        small.store.incidentOpened(SIM_A, one)
        small.store.addCount(rereadsA, at)

        assertThat(small.store.incidentOpened(SIM_A, two)).isEqualTo(OpenResult.OPENED)

        val counters = small.store.counters().gate
        assertThat(counters.incidentsEvicted).isEqualTo(1L)
        assertThat(counters.heldDiscarded).isEqualTo(1L)
        assertThat(small.store.incidentClosed(SIM_A, one, Verdict.INFO)).isEqualTo(CloseResult.NotOpen)
        assertThat(small.stats.keys()).isEmpty()
    }

    @Test
    fun `held samples that fold in are saved like any other sample`() = runTest {
        store.start(setOf(SIM_A))
        store.incidentOpened(SIM_A, one)
        store.addCount(rereadsA, at, 2L)
        assertThat(store.save()).isEqualTo(SaveResult.NothingToSave(pending = 0))

        store.incidentClosed(SIM_A, one, Verdict.INFO)

        assertThat(store.save()).isEqualTo(SaveResult.Saved(rows = 1, pending = 0))
    }
}
