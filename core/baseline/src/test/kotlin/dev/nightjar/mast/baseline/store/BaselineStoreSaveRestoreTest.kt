package dev.nightjar.mast.baseline.store

import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.baseline.stats.BaselineStats
import dev.nightjar.mast.baseline.stats.BinCodec
import dev.nightjar.mast.baseline.stats.SavedBin
import dev.nightjar.mast.baseline.stats.TestTimes.DAY
import dev.nightjar.mast.baseline.stats.TestTimes.HOUR
import dev.nightjar.mast.baseline.stats.TestTimes.MINUTE
import dev.nightjar.mast.baseline.stats.TestTimes.T0
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Test
import kotlin.test.assertFailsWith

@OptIn(ExperimentalCoroutinesApi::class)
class BaselineStoreSaveRestoreTest {

    private val h = StoreHarness()

    @Test
    fun `save writes one row per changed bin and the weekly metric uses bin minus one`() = runTest {
        h.store.start(setOf(SIM_A))
        h.store.addExposure(rereadsA, T0 + 10 * HOUR, T0 + 10 * HOUR + 30 * MINUTE)
        h.store.addCount(rereadsA, T0 + 10 * HOUR + 5 * MINUTE)
        h.store.addExposure(crashesA, T0, T0 + 10 * HOUR)
        h.store.addCount(crashesA, T0 + HOUR)

        val result = h.store.save()

        assertThat(result).isEqualTo(SaveResult.Saved(rows = 2, pending = 0))
        val rereads = h.db.all.single { it.metric == "si_rereads_per_hour" }
        val crashes = h.db.all.single { it.metric == "crashes_per_week" }
        assertThat(rereads.bin).isEqualTo(10)
        assertThat(crashes.bin).isEqualTo(SavedBin.GLOBAL_BIN)
        for (row in h.db.all) {
            assertThat(row.iccidHash).isEqualTo(SIM_A)
            assertThat(row.plmn).isEqualTo("001-01")
            assertThat(row.areaKey).isEmpty()
            assertThat(row.updatedMs).isEqualTo(h.clock.nowMs)
            assertThat(row.learningState).isEqualTo(StoredBin.LEARNING)
            assertThat(BinCodec.decode(row.stats)).isNotNull()
        }
    }

    @Test
    fun `a cluster key is saved as the area key`() = runTest {
        h.store.start(setOf(SIM_A))
        h.store.addExposure(rereadsClusterA, T0 + 10 * HOUR, T0 + 10 * HOUR + 30 * MINUTE)

        h.store.save()

        assertThat(h.db.all.single().areaKey).isEqualTo("lte:001-01:enb:1")
    }

    @Test
    fun `a second save without changes writes nothing`() = runTest {
        h.store.start(setOf(SIM_A))
        h.store.addCount(rereadsA, T0 + 10 * HOUR)
        h.store.save()

        assertThat(h.store.save()).isEqualTo(SaveResult.NothingToSave(pending = 0))
        assertThat(h.db.upsertCalls).isEqualTo(1)
    }

    @Test
    fun `a restart restores every saved bin and gives the same answers`() = runTest {
        h.store.start(setOf(SIM_A))
        h.seedRereads()
        val saved = h.store.save()
        assertThat(saved).isEqualTo(SaveResult.Saved(rows = 168, pending = 0))

        val next = h.restart()
        val start = next.store.start(setOf(SIM_A))

        assertThat(start.tally)
            .isEqualTo(RestoreTally(restored = 168, alreadyRestored = 0, rejected = 0, invalidRows = 0))
        assertThat(start.simsNotLoaded).isEqualTo(0)
        assertThat(next.stats.savedBins(rereadsA)).isEqualTo(h.stats.savedBins(rereadsA))
        assertThat(next.stats.baseline(rereadsA).summary).isEqualTo(h.stats.baseline(rereadsA).summary)
        assertThat(next.stats.baseline(rereadsA).summary).isNotNull()
    }

    @Test
    fun `a second start restores nothing twice`() = runTest {
        h.store.start(setOf(SIM_A))
        h.seedRereads()
        h.store.save()
        val next = h.restart()
        next.store.start(setOf(SIM_A))

        val again = next.store.start(setOf(SIM_A))

        assertThat(again.tally.restored).isEqualTo(0)
        assertThat(again.tally.alreadyRestored).isEqualTo(168)
        assertThat(next.stats.savedBins(rereadsA)).isEqualTo(h.stats.savedBins(rereadsA))
    }

    @Test
    fun `a process kill loses only the samples after the last save`() = runTest {
        h.store.start(setOf(SIM_A))
        h.seedRereads()
        h.store.save()
        val atSave = h.stats.savedBins(rereadsA)
        h.store.addCount(rereadsA, T0 + 10 * HOUR, 50L)

        val next = h.restart()
        next.store.start(setOf(SIM_A))

        assertThat(next.stats.savedBins(rereadsA)).isEqualTo(atSave)
    }

    @Test
    fun `samples that came in before the start merge with the restored bins`() = runTest {
        h.store.start(setOf(SIM_A))
        h.store.addExposure(rereadsA, T0 + 10 * HOUR, T0 + 10 * HOUR + 10 * MINUTE)
        h.store.addCount(rereadsA, T0 + 10 * HOUR, 3L)
        h.store.save()
        val next = h.restart()
        next.store.addCount(rereadsA, T0 + 10 * HOUR + MINUTE, 4L)

        next.store.start(setOf(SIM_A))
        next.store.save()

        val record = checkNotNull(BinCodec.decode(next.db.all.single().stats))
        assertThat(record.counts.sum()).isEqualTo(7L)
    }

    @Test
    fun `save before start keeps the saved history`() = runTest {
        h.store.start(setOf(SIM_A))
        h.store.addExposure(rereadsA, T0 + 10 * HOUR, T0 + 10 * HOUR + 10 * MINUTE)
        h.store.addCount(rereadsA, T0 + 10 * HOUR, 3L)
        h.store.save()
        val history = h.db.all.single()
        val next = h.restart()
        next.store.addCount(rereadsA, T0 + 10 * HOUR + MINUTE, 4L)

        assertThat(next.store.save()).isEqualTo(SaveResult.NothingToSave(pending = 0))
        assertThat(next.db.upsertCalls).isEqualTo(1)
        assertThat(next.db.all.single()).isEqualTo(history)

        // After the start the samples merge with the saved history and the merged bin is written.
        next.store.start(setOf(SIM_A))
        assertThat(next.store.save()).isEqualTo(SaveResult.Saved(rows = 1, pending = 0))
        val record = checkNotNull(BinCodec.decode(next.db.all.single().stats))
        assertThat(record.counts.sum()).isEqualTo(7L)
    }

    @Test
    fun `a damaged row is refused and counted and the other rows restore`() = runTest {
        h.store.start(setOf(SIM_A))
        h.store.addCount(rereadsA, T0 + 10 * HOUR)
        h.store.addCount(rereadsA, T0 + 9 * HOUR)
        h.store.save()
        val victim = h.db.all.first()
        val broken = victim.stats.also { it[10] = (it[10].toInt() xor 0x01).toByte() }
        h.db.putRaw(victim.copyWith(stats = broken))

        val next = h.restart()
        val start = next.store.start(setOf(SIM_A))

        assertThat(start.tally.restored).isEqualTo(1)
        assertThat(start.tally.rejected).isEqualTo(1)
        assertThat(next.stats.counters().rejectedRestores).isEqualTo(1L)
    }

    @Test
    fun `a cut row is refused and counted`() = runTest {
        h.store.start(setOf(SIM_A))
        h.store.addCount(rereadsA, T0 + 10 * HOUR)
        h.store.save()
        val row = h.db.all.single()
        h.db.putRaw(row.copyWith(stats = row.stats.copyOf(BinCodec.SIZE - 1)))

        val start = h.restart().store.start(setOf(SIM_A))

        assertThat(start.tally.rejected).isEqualTo(1)
        assertThat(start.tally.restored).isEqualTo(0)
    }

    @Test
    fun `rows with key fields that are not valid are counted and skipped`() = runTest {
        h.store.start(setOf(SIM_A))
        h.store.addCount(rereadsA, T0 + 10 * HOUR)
        h.store.save()
        val row = h.db.all.single()
        h.db.putRaw(row.copyWith(metric = "no_such_metric"))
        h.db.putRaw(row.copyWith(plmn = "00101"))
        h.db.putRaw(row.copyWith(metric = "rejects_per_hour"))
        h.db.putRaw(row.copyWith(areaKey = "bad key"))

        val next = h.restart()
        val start = next.store.start(setOf(SIM_A))

        assertThat(start.tally.invalidRows).isEqualTo(4)
        assertThat(start.tally.restored).isEqualTo(1)
        assertThat(next.store.counters().invalidRows).isEqualTo(4L)
    }

    @Test
    fun `a row with a bin number that does not fit the metric is refused`() = runTest {
        h.store.start(setOf(SIM_A))
        h.store.addCount(crashesA, T0 + HOUR)
        h.store.save()
        h.db.putRaw(h.db.all.single().copyWith(bin = 3))

        val start = h.restart().store.start(setOf(SIM_A))

        assertThat(start.tally.rejected).isEqualTo(1)
    }

    @Test
    fun `a failed write keeps the bins and the next save writes them`() = runTest {
        h.store.start(setOf(SIM_A))
        h.store.addCount(rereadsA, T0 + 10 * HOUR)
        h.db.failUpserts = 1

        assertThat(h.store.save()).isEqualTo(SaveResult.Failed(pending = 1))
        assertThat(h.store.counters().saveFailures).isEqualTo(1L)
        assertThat(h.store.counters().pendingBins).isEqualTo(1)
        assertThat(h.db.all).isEmpty()

        assertThat(h.store.save()).isEqualTo(SaveResult.Saved(rows = 1, pending = 0))
        assertThat(h.db.all).hasSize(1)
    }

    @Test
    fun `a newer change replaces the waiting copy of the same bin`() = runTest {
        h.store.start(setOf(SIM_A))
        h.store.addCount(rereadsA, T0 + 10 * HOUR)
        h.db.failUpserts = 1
        h.store.save()
        h.store.addCount(rereadsA, T0 + 10 * HOUR + MINUTE)

        assertThat(h.store.save()).isEqualTo(SaveResult.Saved(rows = 1, pending = 0))

        val record = checkNotNull(BinCodec.decode(h.db.all.single().stats))
        assertThat(record.counts.sum()).isEqualTo(2L)
    }

    @Test
    fun `the waiting queue is bounded and counts what it drops`() = runTest {
        val small = StoreHarness(storeConfig = BaselineStoreConfig(maxPendingBins = 2))
        small.store.start(setOf(SIM_A))
        small.db.failUpserts = 1
        for (hour in 0 until 3) small.store.addCount(rereadsA, T0 + hour * HOUR)

        assertThat(small.store.save()).isEqualTo(SaveResult.Failed(pending = 2))
        assertThat(small.store.counters().pendingDropped).isEqualTo(1L)
        assertThat(small.store.save()).isEqualTo(SaveResult.Saved(rows = 2, pending = 0))
        // The oldest bin (hour 0) was dropped.
        assertThat(small.db.all.map { it.bin }).containsExactly(1, 2)
    }

    @Test
    fun `nothing is saved while the clock is not plausible`() = runTest {
        h.store.start(setOf(SIM_A))
        h.store.addCount(rereadsA, T0 + 10 * HOUR)
        h.clock.nowMs = 0L

        assertThat(h.store.save()).isEqualTo(SaveResult.ClockUnknown(pending = 0))
        assertThat(h.db.all).isEmpty()

        h.clock.nowMs = NOW
        assertThat(h.store.save()).isEqualTo(SaveResult.Saved(rows = 1, pending = 0))
    }

    @Test
    fun `a SIM whose saved bins cannot be read writes nothing until a read works`() = runTest {
        h.store.start(setOf(SIM_A))
        h.store.addExposure(rereadsA, T0 + 10 * HOUR, T0 + 10 * HOUR + 10 * MINUTE)
        h.store.addCount(rereadsA, T0 + 10 * HOUR, 3L)
        h.store.save()
        val history = h.db.all.single()
        val next = h.restart()
        next.db.failLoads = 1

        val start = next.store.start(setOf(SIM_A))
        assertThat(start.simsNotLoaded).isEqualTo(1)
        assertThat(next.store.counters().loadFailures).isEqualTo(1L)
        next.store.addCount(rereadsA, T0 + 10 * HOUR + MINUTE, 4L)

        // The read fails again at this save: no bin of the SIM is written.
        next.db.failLoads = 1
        assertThat(next.store.save()).isEqualTo(SaveResult.NothingToSave(pending = 1))
        assertThat(next.db.all.single()).isEqualTo(history)

        // The read works at this save: the merged bin is written, never the partial one.
        assertThat(next.store.save()).isEqualTo(SaveResult.Saved(rows = 1, pending = 0))
        val record = checkNotNull(BinCodec.decode(next.db.all.single().stats))
        assertThat(record.counts.sum()).isEqualTo(7L)
    }

    @Test
    fun `a key learns until it holds three days of data`() = runTest {
        h.store.start(setOf(SIM_A))
        // Sunday and Monday: two days.
        h.store.addExposure(rereadsA, T0 - 1 * DAY, T0 + 10 * HOUR)
        assertThat(h.store.learning(rereadsA)).isEqualTo(LearningInfo(learning = true, days = 2))
        h.store.save()
        assertThat(h.db.all.map { it.learningState }.toSet()).containsExactly(StoredBin.LEARNING)
        assertThat(h.db.all.map { it.learningDays }.toSet()).containsExactly(2)

        // Saturday: the third day.
        h.store.addExposure(rereadsA, T0 - 2 * DAY, T0 - 1 * DAY)
        assertThat(h.store.learning(rereadsA)).isEqualTo(LearningInfo(learning = false, days = 3))
        h.store.save()

        val written = h.db.batches.last()
        assertThat(written).hasSize(24)
        assertThat(written.map { it.learningState }.toSet()).containsExactly(StoredBin.READY)
        assertThat(written.map { it.learningDays }.toSet()).containsExactly(3)
    }

    @Test
    fun `the learning state survives a restart`() = runTest {
        h.store.start(setOf(SIM_A))
        h.store.addExposure(rereadsA, T0 - 6 * DAY, T0 + 10 * HOUR)
        h.store.save()

        val next = h.restart()
        next.store.start(setOf(SIM_A))

        assertThat(next.store.learning(rereadsA)).isEqualTo(LearningInfo(learning = false, days = 7))
        assertThat(next.stats.baseline(rereadsA).learning).isFalse()
    }

    @Test
    fun `a key with no data is learning with zero days`() {
        assertThat(h.store.learning(rereadsB)).isEqualTo(LearningInfo(learning = true, days = 0))
    }

    @Test
    fun `an unknown clock reads as learning, never as ready`() = runTest {
        h.store.addExposure(rereadsA, T0 - 6 * DAY, T0 + 10 * HOUR)
        h.clock.nowMs = BaselineStats.MAX_PLAUSIBLE_MS + 1

        assertThat(h.store.learning(rereadsA).learning).isTrue()
    }

    @Test
    fun `the saver writes nothing while nothing changes`() = runTest {
        h.store.start(setOf(SIM_A))
        backgroundScope.launch { h.store.runSaver() }

        advanceTimeBy(24L * HOUR)
        runCurrent()

        assertThat(h.db.upsertCalls).isEqualTo(0)
    }

    @Test
    fun `the saver writes a full batch of changes when it comes, with no timer`() = runTest {
        val batch = StoreHarness(storeConfig = BaselineStoreConfig(saveAfterChanges = 3))
        batch.store.start(setOf(SIM_A))
        backgroundScope.launch { batch.store.runSaver() }
        runCurrent()
        batch.store.addCount(rereadsA, T0 + 10 * HOUR)
        batch.store.addCount(rereadsA, T0 + 10 * HOUR)
        runCurrent()
        // Two changes are not a full batch: they wait for the next change or for the stop.
        assertThat(batch.db.upsertCalls).isEqualTo(0)

        batch.store.addCount(rereadsA, T0 + 10 * HOUR)

        // No time passes: the mark of the third change alone wakes the saver.
        runCurrent()
        assertThat(batch.db.upsertCalls).isEqualTo(1)
        assertThat(batch.db.all).hasSize(1)
    }

    @Test
    fun `changes that do not fill a batch are written by the save at stop`() = runTest {
        h.store.start(setOf(SIM_A))
        backgroundScope.launch { h.store.runSaver() }
        runCurrent()
        h.store.addCount(rereadsA, T0 + 10 * HOUR)
        runCurrent()
        assertThat(h.db.upsertCalls).isEqualTo(0)

        h.store.save()

        assertThat(h.db.all).hasSize(1)
    }

    @Test
    fun `a reset that comes during a save waits and the save never brings the bins back`() = runTest {
        h.store.start(setOf(SIM_A))
        h.store.addCount(rereadsA, T0 + 10 * HOUR)
        val gate = CompletableDeferred<Unit>()
        h.db.upsertGate = gate
        val save = launch { h.store.save() }
        runCurrent()
        var reset: ResetResult? = null
        val resetJob = launch { reset = h.store.reset(SIM_A) }
        runCurrent()
        assertThat(reset).isNull()

        gate.complete(Unit)
        save.join()
        resetJob.join()

        assertThat(reset).isInstanceOf(ResetResult.Done::class.java)
        assertThat(h.db.all).isEmpty()
        h.db.upsertGate = null
        assertThat(h.store.save()).isEqualTo(SaveResult.NothingToSave(pending = 0))
    }

    @Test
    fun `settings outside their range are refused`() {
        assertFailsWith<IllegalArgumentException> { BaselineStoreConfig(retentionMs = 0L) }
        assertFailsWith<IllegalArgumentException> { BaselineStoreConfig(maxHeldSamples = 0) }
        assertFailsWith<IllegalArgumentException> { BaselineStoreConfig(maxPendingBins = 0) }
        assertFailsWith<IllegalArgumentException> { BaselineStoreConfig(maxExportEntries = -1) }
        assertFailsWith<IllegalArgumentException> { BaselineStoreConfig(maxOpenIncidents = 0) }
    }
}
