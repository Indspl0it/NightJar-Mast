package dev.nightjar.mast.baseline.store

import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.baseline.stats.BaselineStats
import dev.nightjar.mast.baseline.stats.BaselineStatus
import dev.nightjar.mast.baseline.stats.BinCodec
import dev.nightjar.mast.baseline.stats.TestTimes.DAY
import dev.nightjar.mast.baseline.stats.TestTimes.HOUR
import dev.nightjar.mast.baseline.stats.TestTimes.MINUTE
import dev.nightjar.mast.baseline.stats.TestTimes.T0
import dev.nightjar.mast.baseline.stats.UnknownReason
import dev.nightjar.mast.core.api.model.detection.IncidentId
import kotlinx.coroutines.test.runTest
import org.junit.Test

class SimChangeAndResetTest {

    private val h = StoreHarness()
    private val retention = BaselineStoreConfig.DEFAULT_RETENTION_MS

    @Test
    fun `a new SIM starts fresh keys and the saved bins of the old SIM stay`() = runTest {
        h.store.start(setOf(SIM_A))
        h.seedRereads(rereadsA)
        h.store.save()

        val change = h.store.simsChanged(setOf(SIM_B))

        assertThat(change.simsRetired).isEqualTo(1)
        assertThat(change.keysRetired).isEqualTo(1)
        assertThat(h.stats.keys()).isEmpty()
        assertThat(h.db.rowsOf(SIM_A)).hasSize(168)
        assertThat(h.store.learning(rereadsB)).isEqualTo(LearningInfo(learning = true, days = 0))
        val answer = h.stats.baseline(rereadsB).tail(5.0)
        assertThat(answer.status).isEqualTo(BaselineStatus.UNKNOWN)
        assertThat(answer.learning).isTrue()
    }

    @Test
    fun `a SIM change saves the changes of the old SIM first`() = runTest {
        h.store.start(setOf(SIM_A))
        h.store.addCount(rereadsA, T0 + 10 * HOUR)

        val change = h.store.simsChanged(setOf(SIM_B))

        assertThat(change.save).isEqualTo(SaveResult.Saved(rows = 1, pending = 0))
        assertThat(h.db.rowsOf(SIM_A)).hasSize(1)
    }

    @Test
    fun `a SIM that comes back within the retention time restores its bins`() = runTest {
        h.store.start(setOf(SIM_A))
        h.seedRereads(rereadsA)
        h.store.save()
        val learned = h.stats.savedBins(rereadsA)
        h.store.simsChanged(setOf(SIM_B))
        h.clock.advance(HOUR)

        val back = h.store.simsChanged(setOf(SIM_A, SIM_B))

        assertThat(back.restore.restored).isEqualTo(168)
        assertThat(h.stats.savedBins(rereadsA)).isEqualTo(learned)
    }

    @Test
    fun `the saved bins of an old SIM are deleted when their last save is 28 days old`() = runTest {
        h.store.start(setOf(SIM_A))
        h.store.addCount(rereadsA, T0 + 10 * HOUR)
        h.store.simsChanged(setOf(SIM_B))
        assertThat(h.db.rowsOf(SIM_A)).hasSize(1)

        h.clock.advance(retention - 1)
        val early = h.store.simsChanged(setOf(SIM_B))
        assertThat(early.purge.simsDeleted).isEqualTo(0)
        assertThat(h.db.rowsOf(SIM_A)).hasSize(1)

        h.clock.advance(1)
        val due = h.store.simsChanged(setOf(SIM_B))
        assertThat(due.purge)
            .isEqualTo(PurgeResult(simsDeleted = 1, rowsDeleted = 1, clockUnknown = false, failed = false))
        assertThat(h.db.rowsOf(SIM_A)).isEmpty()
        assertThat(h.store.counters().rowsPurged).isEqualTo(1L)
    }

    @Test
    fun `the periodic save runs the retention check once a day`() = runTest {
        h.store.start(setOf(SIM_A))
        h.store.addCount(rereadsA, T0 + 10 * HOUR)
        h.store.simsChanged(setOf(SIM_B))

        h.clock.advance(retention)
        h.store.save()

        assertThat(h.db.rowsOf(SIM_A)).isEmpty()
    }

    @Test
    fun `the saved bins of a current SIM are never deleted`() = runTest {
        h.store.start(setOf(SIM_A))
        h.store.addCount(rereadsA, T0 + 10 * HOUR)
        h.store.save()

        h.clock.advance(2 * retention)
        val change = h.store.simsChanged(setOf(SIM_A))

        assertThat(change.purge.simsDeleted).isEqualTo(0)
        assertThat(h.db.rowsOf(SIM_A)).hasSize(1)
    }

    @Test
    fun `a save time after the clock never counts as old`() = runTest {
        h.store.start(setOf(SIM_B))
        h.db.putRaw(
            StoredBin(SIM_A, "001-01", "si_rereads_per_hour", "", 10, ByteArray(4), StoredBin.LEARNING, 0, NOW + 400 * DAY),
        )

        val change = h.store.simsChanged(setOf(SIM_B))

        assertThat(change.purge.simsDeleted).isEqualTo(0)
        assertThat(h.db.rowsOf(SIM_A)).hasSize(1)
    }

    @Test
    fun `nothing is deleted while the clock is not plausible`() = runTest {
        h.store.start(setOf(SIM_A))
        h.store.addCount(rereadsA, T0 + 10 * HOUR)
        h.store.simsChanged(setOf(SIM_B))

        h.clock.nowMs = BaselineStats.MAX_PLAUSIBLE_MS + 1
        val change = h.store.simsChanged(setOf(SIM_B))

        assertThat(change.purge.clockUnknown).isTrue()
        assertThat(h.db.rowsOf(SIM_A)).hasSize(1)
    }

    @Test
    fun `a refused retention read is counted and tried again later`() = runTest {
        h.store.start(setOf(SIM_A))
        h.store.addCount(rereadsA, T0 + 10 * HOUR)
        h.store.simsChanged(setOf(SIM_B))
        h.clock.advance(retention)
        // The save inside the change checks once, and the change checks once more.
        h.db.failLastUpdates = 2

        val failed = h.store.simsChanged(setOf(SIM_B))
        assertThat(failed.purge.failed).isTrue()
        assertThat(h.store.counters().purgeFailures).isEqualTo(2L)
        assertThat(h.db.rowsOf(SIM_A)).hasSize(1)

        h.store.simsChanged(setOf(SIM_B))
        assertThat(h.db.rowsOf(SIM_A)).isEmpty()
    }

    @Test
    fun `held samples of a SIM that leaves are discarded`() = runTest {
        h.store.start(setOf(SIM_A))
        h.store.incidentOpened(SIM_A, IncidentId(7L))
        h.store.addCount(rereadsA, T0 + 10 * HOUR)

        val change = h.store.simsChanged(setOf(SIM_B))

        assertThat(change.heldDiscarded).isEqualTo(1)
        assertThat(h.store.counters().gate.openIncidents).isEqualTo(0)
    }

    @Test
    fun `a SIM that leaves before its saved bins could be read never overwrites them`() = runTest {
        h.store.start(setOf(SIM_A))
        h.store.addExposure(rereadsA, T0 + 10 * HOUR, T0 + 10 * HOUR + HOUR / 4)
        h.store.save()
        val history = h.db.rowsOf(SIM_A).single()
        val next = h.restart()
        next.db.failLoads = 1
        next.store.start(setOf(SIM_A))
        next.store.addCount(rereadsA, T0 + 10 * HOUR)
        next.db.failLoads = 1

        next.store.simsChanged(setOf(SIM_B))
        next.store.save()

        assertThat(next.db.rowsOf(SIM_A).single()).isEqualTo(history)
        assertThat(next.store.counters().pendingDropped).isEqualTo(1L)
    }

    @Test
    fun `a sample of a SIM not yet announced is not written until simsChanged merged its rows`() = runTest {
        h.store.start(setOf(SIM_A))
        h.store.addExposure(rereadsA, T0 + 10 * HOUR, T0 + 10 * HOUR + 10 * MINUTE)
        h.store.addCount(rereadsA, T0 + 10 * HOUR, 3L)
        h.store.save()
        val history = h.db.rowsOf(SIM_A).single()
        val next = h.restart()
        next.store.start(setOf(SIM_B))
        next.store.addCount(rereadsA, T0 + 10 * HOUR + MINUTE, 4L)

        assertThat(next.store.save()).isEqualTo(SaveResult.NothingToSave(pending = 1))
        assertThat(next.db.rowsOf(SIM_A).single()).isEqualTo(history)

        next.store.simsChanged(setOf(SIM_A, SIM_B))
        assertThat(next.store.save()).isEqualTo(SaveResult.Saved(rows = 1, pending = 0))

        val record = checkNotNull(BinCodec.decode(next.db.rowsOf(SIM_A).single().stats))
        assertThat(record.counts.sum()).isEqualTo(7L)
        assertThat(next.store.counters().pendingDropped).isEqualTo(0L)
    }

    @Test
    fun `a reset forgets memory, waiting and saved bins and answers as learning`() = runTest {
        h.store.start(setOf(SIM_A))
        h.seedRereads(rereadsA)
        h.store.save()
        h.store.incidentOpened(SIM_A, IncidentId(1L))
        h.store.addCount(rereadsA, T0 + 10 * HOUR)

        val result = h.store.reset(SIM_A)

        assertThat(result).isEqualTo(ResetResult.Done(keysRemoved = 1, rowsDeleted = 168, heldDiscarded = 1))
        assertThat(h.stats.keys()).isEmpty()
        assertThat(h.db.rowsOf(SIM_A)).isEmpty()
        assertThat(h.store.learning(rereadsA)).isEqualTo(LearningInfo(learning = true, days = 0))
        val view = h.stats.baseline(rereadsA)
        assertThat(view.summary).isNull()
        assertThat(view.ratio(5.0).unknownReason).isEqualTo(UnknownReason.NO_DATA)
        assertThat(view.ratio(5.0).learning).isTrue()
    }

    @Test
    fun `a reset drops a waiting bin so a later save does not bring it back`() = runTest {
        h.store.start(setOf(SIM_A))
        h.store.addCount(rereadsA, T0 + 10 * HOUR)
        h.db.failUpserts = 1
        h.store.save()

        h.store.reset(SIM_A)

        assertThat(h.store.save()).isEqualTo(SaveResult.NothingToSave(pending = 0))
        assertThat(h.db.all).isEmpty()
    }

    @Test
    fun `a reset of one SIM keeps the other SIM`() = runTest {
        h.store.start(setOf(SIM_A, SIM_B))
        h.store.addCount(rereadsA, T0 + 10 * HOUR)
        h.store.addCount(rereadsB, T0 + 10 * HOUR)
        h.store.save()

        h.store.reset(SIM_A)

        assertThat(h.stats.keys()).containsExactly(rereadsB)
        assertThat(h.db.rowsOf(SIM_B)).hasSize(1)
    }

    @Test
    fun `a reset with a refused delete writes nothing of the SIM until the delete works`() = runTest {
        h.store.start(setOf(SIM_A))
        h.store.addCount(rereadsA, T0 + 9 * HOUR)
        h.store.save()
        h.db.failDeletes = 2

        val result = h.store.reset(SIM_A)
        assertThat(result).isEqualTo(ResetResult.DeleteFailed(keysRemoved = 1, heldDiscarded = 0))
        h.store.addCount(rereadsA, T0 + 10 * HOUR)

        assertThat(h.store.save()).isEqualTo(SaveResult.NothingToSave(pending = 1))
        assertThat(h.db.rowsOf(SIM_A).single().bin).isEqualTo(9)
        assertThat(h.store.counters().deleteFailures).isEqualTo(2L)

        assertThat(h.store.save()).isEqualTo(SaveResult.Saved(rows = 1, pending = 0))
        assertThat(h.db.rowsOf(SIM_A).single().bin).isEqualTo(10)
    }

    @Test
    fun `a SIM that comes in during a refused reset delete restores nothing old`() = runTest {
        h.store.start(setOf(SIM_A))
        h.store.addCount(rereadsA, T0 + 9 * HOUR)
        h.store.save()
        h.store.simsChanged(setOf(SIM_B))
        h.db.failDeletes = 1
        h.store.reset(SIM_A)

        val back = h.store.simsChanged(setOf(SIM_A, SIM_B))

        assertThat(back.restore.restored).isEqualTo(0)
        assertThat(h.db.rowsOf(SIM_A)).isEmpty()
        assertThat(h.stats.keys()).isEmpty()
    }
}
