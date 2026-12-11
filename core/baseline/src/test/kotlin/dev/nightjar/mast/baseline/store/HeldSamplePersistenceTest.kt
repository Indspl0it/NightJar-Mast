package dev.nightjar.mast.baseline.store

import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.baseline.stats.BaselineKey
import dev.nightjar.mast.baseline.stats.BinCodec
import dev.nightjar.mast.baseline.stats.TestKeys
import dev.nightjar.mast.baseline.stats.TestTimes.HOUR
import dev.nightjar.mast.baseline.stats.TestTimes.MINUTE
import dev.nightjar.mast.baseline.stats.TestTimes.T0
import dev.nightjar.mast.core.api.model.detection.IncidentId
import dev.nightjar.mast.core.api.model.detection.Verdict
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Test

/** Held samples survive a process kill, and a restart treats them exactly as a live hold. */
@OptIn(ExperimentalCoroutinesApi::class)
class HeldSamplePersistenceTest {

    private val held = FakeHeldPersistence()
    private val h = StoreHarness(held = held)
    private val at = T0 + 10 * HOUR
    private val one = IncidentId(1L)
    private val two = IncidentId(2L)

    private fun countIn(harness: StoreHarness, key: BaselineKey): Long =
        harness.stats.savedBins(key).sumOf { saved -> checkNotNull(BinCodec.decode(saved.data)).counts.sum() }

    @Test
    fun `a held sample is written with every field`() = runTest {
        h.store.start(setOf(SIM_A))
        h.store.incidentOpened(SIM_A, one)
        h.store.addCount(rereadsA, at, 5L)
        h.store.addTrials(TestKeys.exposure, at, 1L, 2L)
        h.store.addExposure(rereadsA, at, at + 10 * MINUTE)

        h.store.save()

        val rows = held.sorted
        assertThat(rows).hasSize(3)
        val count = rows[0]
        assertThat(count.kind).isEqualTo(HeldRow.KIND_COUNT)
        assertThat(count.iccidHash).isEqualTo(SIM_A)
        assertThat(count.plmn).isEqualTo("001-01")
        assertThat(count.metric).isEqualTo(rereadsA.metric.key)
        assertThat(count.cluster).isNull()
        assertThat(listOf(count.a, count.b, count.c)).containsExactly(at, 5L, 0L).inOrder()
        assertThat(count.tainted).isFalse()
        assertThat(count.waitingFor).containsExactly(1L)
        assertThat(listOf(rows[1].kind, rows[1].a, rows[1].b, rows[1].c))
            .containsExactly(HeldRow.KIND_TRIALS, at, 1L, 2L).inOrder()
        assertThat(listOf(rows[2].kind, rows[2].a, rows[2].b))
            .containsExactly(HeldRow.KIND_EXPOSURE, at, at + 10 * MINUTE).inOrder()
    }

    @Test
    fun `a cluster key is saved and comes back`() = runTest {
        h.store.start(setOf(SIM_A))
        h.store.incidentOpened(SIM_A, one)
        h.store.addCount(rereadsClusterA, at, 1L)
        h.store.save()

        assertThat(held.sorted.single().cluster).isEqualTo("lte:001-01:enb:1")
        val after = h.restart()
        after.store.start(setOf(SIM_A))
        after.store.incidentOpened(SIM_A, one)
        after.store.incidentClosed(SIM_A, one, Verdict.INFO)

        assertThat(countIn(after, rereadsClusterA)).isEqualTo(1L)
    }

    @Test
    fun `a process kill loses no held sample and an information close folds it after the restart`() = runTest {
        h.store.start(setOf(SIM_A))
        h.store.incidentOpened(SIM_A, one)
        h.store.addCount(rereadsA, at, 5L)
        h.store.save()

        // The process dies. A new process starts on the same tables.
        val after = h.restart()
        val start = after.store.start(setOf(SIM_A))
        assertThat(start.tally.rejected).isEqualTo(0)
        assertThat(after.store.counters().gate.held).isEqualTo(1)
        assertThat(after.store.counters().gate.heldRestored).isEqualTo(1L)
        assertThat(after.store.incidentOpened(SIM_A, one)).isEqualTo(OpenResult.ALREADY_OPEN)
        assertThat(after.store.incidentsReconciled()).isEqualTo(0)

        val closed = after.store.incidentClosed(SIM_A, one, Verdict.INFO)

        assertThat(closed).isEqualTo(CloseResult.Closed(folded = 1, discarded = 0, stillHeld = 0))
        assertThat(countIn(after, rereadsA)).isEqualTo(5L)
        after.store.save()
        assertThat(held.rows).isEmpty()
    }

    @Test
    fun `a restored sample is discarded when its incident closes with a higher verdict`() = runTest {
        h.store.start(setOf(SIM_A))
        h.store.incidentOpened(SIM_A, one)
        h.store.addCount(rereadsA, at, 5L)
        h.store.save()

        val after = h.restart()
        after.store.start(setOf(SIM_A))
        after.store.incidentOpened(SIM_A, one)

        val closed = after.store.incidentClosed(SIM_A, one, Verdict.LIKELY_ATTACK)

        assertThat(closed).isEqualTo(CloseResult.Closed(folded = 0, discarded = 1, stillHeld = 0))
        assertThat(after.stats.keys()).isEmpty()
        after.store.save()
        assertThat(held.rows).isEmpty()
    }

    @Test
    fun `an incident that closed while the app did not run discards its saved samples`() = runTest {
        h.store.start(setOf(SIM_A))
        h.store.incidentOpened(SIM_A, one)
        h.store.addCount(rereadsA, at, 5L)
        h.store.save()

        val after = h.restart()
        after.store.start(setOf(SIM_A))
        // The incident list after the restart does not hold incident 1.
        val closed = after.store.incidentsReconciled()

        assertThat(closed).isEqualTo(1)
        assertThat(after.stats.keys()).isEmpty()
        assertThat(after.store.counters().gate.held).isEqualTo(0)
        after.store.save()
        assertThat(held.rows).isEmpty()
    }

    @Test
    fun `reconcile taints a sample that waited for a closed incident and keeps it for the open one`() = runTest {
        h.store.start(setOf(SIM_A))
        h.store.incidentOpened(SIM_A, one)
        h.store.incidentOpened(SIM_A, two)
        h.store.addCount(rereadsA, at, 5L)
        h.store.save()

        val after = h.restart()
        after.store.start(setOf(SIM_A))
        // Only incident 2 is still open.
        after.store.incidentOpened(SIM_A, two)
        val reconciled = after.store.incidentsReconciled()

        assertThat(reconciled).isEqualTo(1)
        // Incident 1 closed with an unknown verdict, so the sample is tainted. It still waits for 2.
        assertThat(after.store.counters().gate.held).isEqualTo(1)
        val closed = after.store.incidentClosed(SIM_A, two, Verdict.INFO)
        assertThat(closed).isEqualTo(CloseResult.Closed(folded = 0, discarded = 1, stillHeld = 0))
        assertThat(after.stats.keys()).isEmpty()
    }

    @Test
    fun `an open incident that no sample waits for is not touched by a restart`() = runTest {
        h.store.start(setOf(SIM_A))
        h.store.incidentOpened(SIM_A, one)
        h.store.save()

        val after = h.restart()
        after.store.start(setOf(SIM_A))
        after.store.incidentOpened(SIM_A, one)
        assertThat(after.store.incidentsReconciled()).isEqualTo(0)

        assertThat(after.store.addCount(rereadsA, at, 1L)).isEqualTo(RecordResult.Held)
    }

    @Test
    fun `saved samples of a SIM that is not in the phone are deleted at the start`() = runTest {
        h.store.start(setOf(SIM_A, SIM_B))
        h.store.incidentOpened(SIM_A, one)
        h.store.incidentOpened(SIM_B, one)
        h.store.addCount(rereadsA, at, 1L)
        h.store.addCount(rereadsB, at, 1L)
        h.store.save()
        assertThat(held.rows).hasSize(2)

        val after = h.restart()
        after.store.start(setOf(SIM_A))
        after.store.save()

        assertThat(after.store.counters().gate.held).isEqualTo(1)
        assertThat(held.sorted.map { it.iccidHash }).containsExactly(SIM_A)
    }

    @Test
    fun `a saved row that is not valid is deleted and never held`() = runTest {
        val row = { id: Long, metric: String, kind: Int, b: Long, c: Long ->
            HeldRow(id, SIM_A, kind, "001-01", metric, null, at, b, c, false, listOf(1L))
        }
        held.rows[1L] = row(1L, "no_such_metric", HeldRow.KIND_COUNT, 1L, 0L)
        held.rows[2L] = row(2L, rereadsA.metric.key, HeldRow.KIND_COUNT, -4L, 0L)
        held.rows[3L] = row(3L, rereadsA.metric.key, 9, 1L, 0L)
        held.rows[4L] = row(4L, TestKeys.exposure.metric.key, HeldRow.KIND_TRIALS, 5L, 2L)
        held.rows[5L] = row(5L, rereadsA.metric.key, HeldRow.KIND_EXPOSURE, 1L, 0L)
        held.rows[6L] = HeldRow(6L, SIM_A, HeldRow.KIND_COUNT, "bad", rereadsA.metric.key, null, at, 1L, 0L, false, listOf(1L))
        held.rows[7L] = HeldRow(7L, SIM_A, HeldRow.KIND_COUNT, "001-01", rereadsA.metric.key, null, at, 1L, 0L, false, emptyList())
        h.store.start(setOf(SIM_A))

        h.store.save()

        assertThat(h.store.counters().gate.held).isEqualTo(0)
        assertThat(held.rows).isEmpty()
    }

    @Test
    fun `a taint and a shorter wait list are saved`() = runTest {
        h.store.start(setOf(SIM_A))
        h.store.incidentOpened(SIM_A, one)
        h.store.incidentOpened(SIM_A, two)
        h.store.addCount(rereadsA, at, 5L)
        h.store.save()
        assertThat(held.sorted.single().waitingFor).containsExactly(1L, 2L)

        h.store.incidentClosed(SIM_A, one, Verdict.WORTH_A_LOOK)
        h.store.save()

        val row = held.sorted.single()
        assertThat(row.tainted).isTrue()
        assertThat(row.waitingFor).containsExactly(2L)
        // After the restart the sample is still tainted: the last close discards it.
        val after = h.restart()
        after.store.start(setOf(SIM_A))
        after.store.incidentOpened(SIM_A, two)
        val closed = after.store.incidentClosed(SIM_A, two, Verdict.INFO)
        assertThat(closed).isEqualTo(CloseResult.Closed(folded = 0, discarded = 1, stillHeld = 0))
    }

    @Test
    fun `a folded sample has its held row deleted in the same save that writes its bin`() = runTest {
        h.store.start(setOf(SIM_A))
        h.store.incidentOpened(SIM_A, one)
        h.store.addCount(rereadsA, at, 5L)
        h.store.save()
        h.store.incidentClosed(SIM_A, one, Verdict.INFO)

        val result = h.store.save()

        assertThat(held.rows).isEmpty()
        assertThat(result).isInstanceOf(SaveResult.Saved::class.java)
        assertThat(h.db.rowsOf(SIM_A)).isNotEmpty()
        // The write that deleted the held row came before the write of the bins.
        assertThat(held.writes.last().first).containsExactly(1L)
    }

    @Test
    fun `a failed held write leaves the changes on the list and the next save writes them`() = runTest {
        h.store.start(setOf(SIM_A))
        h.store.incidentOpened(SIM_A, one)
        h.store.addCount(rereadsA, at, 5L)
        held.failApplies = 1

        h.store.save()

        assertThat(held.rows).isEmpty()
        assertThat(h.store.counters().heldSaveFailures).isEqualTo(1L)
        h.store.save()
        assertThat(held.sorted).hasSize(1)
    }

    @Test
    fun `a failed held write never blocks the bins`() = runTest {
        h.store.start(setOf(SIM_A))
        h.store.addCount(rereadsA, at, 5L)
        h.store.incidentOpened(SIM_A, one)
        h.store.addCount(rereadsA, at, 1L)
        held.failApplies = 5

        val result = h.store.save()

        assertThat(result).isEqualTo(SaveResult.Saved(rows = 1, pending = 0))
        assertThat(h.db.rowsOf(SIM_A)).hasSize(1)
    }

    @Test
    fun `a failed held delete keeps the folded bin unsaved so a kill never counts the sample twice`() = runTest {
        h.store.start(setOf(SIM_A))
        h.store.incidentOpened(SIM_A, one)
        h.store.addCount(rereadsA, at, 5L)
        h.store.save()
        assertThat(held.sorted).hasSize(1)
        // The sample folds. Its held row delete fails in the next save.
        h.store.incidentClosed(SIM_A, one, Verdict.INFO)
        held.failApplies = 1

        h.store.save()

        // The held row stays and the bin that holds the sample is not written. The old code wrote it.
        assertThat(held.sorted).hasSize(1)
        assertThat(h.db.rowsOf(SIM_A)).isEmpty()
        assertThat(h.store.counters().heldSaveFailures).isEqualTo(1L)
        assertThat(h.store.counters().binsHeldForHeldDelete).isGreaterThan(0L)

        // The process dies here. The new process restores the held row and folds it once.
        val after = h.restart()
        after.store.start(setOf(SIM_A))
        after.store.incidentOpened(SIM_A, one)
        after.store.incidentClosed(SIM_A, one, Verdict.INFO)
        assertThat(countIn(after, rereadsA)).isEqualTo(5L)
    }

    @Test
    fun `after a failed held delete the next save deletes the row and then writes the bin`() = runTest {
        h.store.start(setOf(SIM_A))
        h.store.incidentOpened(SIM_A, one)
        h.store.addCount(rereadsA, at, 5L)
        h.store.save()
        h.store.incidentClosed(SIM_A, one, Verdict.INFO)
        held.failApplies = 1
        h.store.save()
        assertThat(h.db.rowsOf(SIM_A)).isEmpty()

        val result = h.store.save()

        assertThat(held.rows).isEmpty()
        assertThat(result).isInstanceOf(SaveResult.Saved::class.java)
        assertThat(h.db.rowsOf(SIM_A)).hasSize(1)
        // The held delete is confirmed, so a later save holds nothing back.
        val held2 = h.store.counters().binsHeldForHeldDelete
        h.store.addCount(rereadsA, at, 1L)
        h.store.save()
        assertThat(h.store.counters().binsHeldForHeldDelete).isEqualTo(held2)
    }

    @Test
    fun `a failed held delete holds back only the bins of the key that the sample folded into`() = runTest {
        h.store.start(setOf(SIM_A))
        h.store.incidentOpened(SIM_A, one)
        h.store.addCount(rereadsA, at, 5L)
        h.store.save()
        h.store.incidentClosed(SIM_A, one, Verdict.INFO)
        // A sample of another key comes after the close, so it goes to the statistics at once.
        h.store.addCount(crashesA, at, 1L)
        held.failApplies = 1

        h.store.save()

        val rows = h.db.rowsOf(SIM_A)
        assertThat(rows).hasSize(1)
        assertThat(rows.single().metric).isNotEqualTo(rereadsA.metric.key)
        assertThat(held.sorted).hasSize(1)
    }

    @Test
    fun `a sample that folds while its row is being written keeps its bin back until the row is deleted`() = runTest {
        h.store.start(setOf(SIM_A))
        h.store.incidentOpened(SIM_A, one)
        h.store.addCount(rereadsA, at, 5L)

        // Thread one: a save stops inside the held write. Thread two: the incident closes and the
        // sample folds, with no saved row known to the gate yet. A latch orders the two.
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        held.applyEntered = entered
        held.applyGate = release
        val firstSave = launch { h.store.save() }
        runCurrent()
        assertThat(entered.isCompleted).isTrue()
        h.store.incidentClosed(SIM_A, one, Verdict.INFO)
        held.applyGate = null
        held.applyEntered = null
        release.complete(Unit)
        runCurrent()
        firstSave.join()

        // The row was written and the bin was not: a kill now folds the sample once.
        assertThat(held.sorted).hasSize(1)
        assertThat(h.db.rowsOf(SIM_A)).isEmpty()
        h.store.save()
        assertThat(held.rows).isEmpty()
        assertThat(h.db.rowsOf(SIM_A)).hasSize(1)
    }

    @Test
    fun `nothing is written until the saved rows were read and the read is tried again at the next save`() = runTest {
        held.rows[9L] = HeldRow(9L, SIM_A, HeldRow.KIND_COUNT, "001-01", rereadsA.metric.key, null, at, 1L, 0L, false, listOf(7L))
        // The read at the start fails, and so does the read that the next save tries.
        held.failLoads = 2
        h.store.start(setOf(SIM_A))
        h.store.incidentOpened(SIM_A, one)
        h.store.addCount(rereadsA, at, 5L)

        h.store.save()

        // The read failed: the saved row 9 is untouched and the new sample is not written over it.
        assertThat(held.sorted.map { it.id }).containsExactly(9L)
        assertThat(held.applyCalls).isEqualTo(0)

        h.store.save()

        // The next save read the row and wrote the new sample. The new sample did not take ID 9.
        assertThat(h.store.counters().gate.heldRestored).isEqualTo(1L)
        assertThat(held.sorted).hasSize(2)
        assertThat(held.sorted.map { it.id }.toSet()).hasSize(2)
    }

    @Test
    fun `a sample that came in before the start and a saved row with the same ID both survive`() = runTest {
        // The old process saved a row with ID 1.
        val old = StoreHarness(clock = h.clock, db = h.db, held = held)
        old.store.start(setOf(SIM_A))
        old.store.incidentOpened(SIM_A, one)
        old.store.addCount(rereadsA, at, 5L)
        old.store.save()
        assertThat(held.sorted.single().id).isEqualTo(1L)

        // The new process gets a live incident and a sample before its start. It takes ID 1 too.
        val after = old.restart()
        after.store.incidentOpened(SIM_A, two)
        after.store.addCount(rereadsA, at, 7L)
        after.store.start(setOf(SIM_A))
        after.store.save()

        assertThat(held.sorted).hasSize(2)
        assertThat(held.sorted.map { it.id }.toSet()).hasSize(2)
        assertThat(held.sorted.map { it.b }).containsExactly(5L, 7L)
        assertThat(after.store.counters().gate.held).isEqualTo(2)
    }

    @Test
    fun `a second start restores nothing twice`() = runTest {
        h.store.start(setOf(SIM_A))
        h.store.incidentOpened(SIM_A, one)
        h.store.addCount(rereadsA, at, 5L)
        h.store.save()

        val after = h.restart()
        after.store.start(setOf(SIM_A))
        after.store.start(setOf(SIM_A))

        assertThat(after.store.counters().gate.held).isEqualTo(1)
    }

    @Test
    fun `a sample dropped because the queue is full is deleted from the saved rows`() = runTest {
        val small = StoreHarness(held = held, storeConfig = BaselineStoreConfig(maxHeldSamples = 2))
        small.store.start(setOf(SIM_A))
        small.store.incidentOpened(SIM_A, one)
        small.store.addCount(rereadsA, at, 1L)
        small.store.addCount(rereadsA, at, 2L)
        small.store.save()
        assertThat(held.sorted.map { it.b }).containsExactly(1L, 2L)

        small.store.addCount(rereadsA, at, 3L)
        small.store.save()

        assertThat(held.sorted.map { it.b }).containsExactly(2L, 3L)
    }

    @Test
    fun `a reset removes the saved held samples of that SIM only`() = runTest {
        h.store.start(setOf(SIM_A, SIM_B))
        h.store.incidentOpened(SIM_A, one)
        h.store.incidentOpened(SIM_B, one)
        h.store.addCount(rereadsA, at, 1L)
        h.store.addCount(rereadsB, at, 1L)
        h.store.save()

        h.store.reset(SIM_A)

        assertThat(held.sorted.map { it.iccidHash }).containsExactly(SIM_B)
    }

    @Test
    fun `a SIM that leaves takes its saved held samples with it`() = runTest {
        h.store.start(setOf(SIM_A, SIM_B))
        h.store.incidentOpened(SIM_A, one)
        h.store.incidentOpened(SIM_B, one)
        h.store.addCount(rereadsA, at, 1L)
        h.store.addCount(rereadsB, at, 1L)
        h.store.save()

        h.store.simsChanged(setOf(SIM_B))

        assertThat(held.sorted.map { it.iccidHash }).containsExactly(SIM_B)
    }

    @Test
    fun `a change that comes while a save runs stays on the list`() = runTest {
        h.store.start(setOf(SIM_A))
        h.store.incidentOpened(SIM_A, one)
        h.store.incidentOpened(SIM_A, two)
        h.store.addCount(rereadsA, at, 1L)

        // The first save stops inside the write.
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        held.applyEntered = entered
        held.applyGate = release
        val firstSave = launch { h.store.save() }
        runCurrent()
        assertThat(entered.isCompleted).isTrue()

        // While it waits: a new sample comes, and incident 1 closes with a higher verdict, which
        // taints the first sample and changes its row.
        h.store.addCount(rereadsA, at, 2L)
        h.store.incidentClosed(SIM_A, one, Verdict.WORTH_A_LOOK)
        held.applyGate = null
        held.applyEntered = null
        release.complete(Unit)
        runCurrent()
        firstSave.join()

        // The first write did not see these changes. A second save writes them.
        h.store.save()

        val rows = held.sorted
        assertThat(rows).hasSize(2)
        assertThat(rows.map { it.b }).containsExactly(1L, 2L)
        assertThat(rows.all { it.tainted }).isTrue()
        assertThat(rows.all { it.waitingFor == listOf(2L) }).isTrue()
    }

    @Test
    fun `a sample that leaves while a save runs is deleted by the next save`() = runTest {
        h.store.start(setOf(SIM_A))
        h.store.incidentOpened(SIM_A, one)
        h.store.addCount(rereadsA, at, 1L)

        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        held.applyEntered = entered
        held.applyGate = release
        val firstSave = launch { h.store.save() }
        runCurrent()
        assertThat(entered.isCompleted).isTrue()

        // The sample folds while its row is being written.
        h.store.incidentClosed(SIM_A, one, Verdict.INFO)
        held.applyGate = null
        held.applyEntered = null
        release.complete(Unit)
        runCurrent()
        firstSave.join()
        assertThat(held.sorted).hasSize(1)

        h.store.save()

        assertThat(held.rows).isEmpty()
    }

    @Test
    fun `a held sample asks for a save at once and a plain sample does not`() = runTest {
        h.store.start(setOf(SIM_A))
        backgroundScope.launch { h.store.runSaver() }
        runCurrent()

        h.store.addCount(rereadsA, at, 1L)
        runCurrent()
        assertThat(held.rows).isEmpty()
        assertThat(h.db.all).isEmpty()

        h.store.incidentOpened(SIM_A, one)
        h.store.addCount(rereadsA, at, 5L)
        runCurrent()

        assertThat(held.sorted).hasSize(1)
    }

    @Test
    fun `without a held store the samples stay in memory as before`() = runTest {
        val plain = StoreHarness()
        plain.store.start(setOf(SIM_A))
        plain.store.incidentOpened(SIM_A, one)

        assertThat(plain.store.addCount(rereadsA, at, 5L)).isEqualTo(RecordResult.Held)
        assertThat(plain.store.save()).isEqualTo(SaveResult.NothingToSave(0))
        assertThat(plain.store.incidentsReconciled()).isEqualTo(0)
    }

    @Test
    fun `a restart that finds more saved samples than the queue holds drops the oldest`() = runTest {
        val big = StoreHarness(held = held)
        big.store.start(setOf(SIM_A))
        big.store.incidentOpened(SIM_A, one)
        for (n in 1L..4L) big.store.addCount(rereadsA, at, n)
        big.store.save()
        assertThat(held.sorted).hasSize(4)

        val after = StoreHarness(clock = big.clock, db = big.db, held = held, storeConfig = BaselineStoreConfig(maxHeldSamples = 2))
        after.store.start(setOf(SIM_A))
        after.store.save()

        assertThat(after.store.counters().gate.held).isEqualTo(2)
        assertThat(held.sorted.map { it.b }).containsExactly(3L, 4L)
    }
}
