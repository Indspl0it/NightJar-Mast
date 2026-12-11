package dev.nightjar.mast.baseline.store

import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.baseline.stats.BaselineConfig
import dev.nightjar.mast.baseline.stats.BaselineKey
import dev.nightjar.mast.baseline.stats.BaselineMetric
import dev.nightjar.mast.baseline.stats.BinCodec
import dev.nightjar.mast.baseline.stats.TestKeys
import dev.nightjar.mast.baseline.stats.TestTimes.HOUR
import dev.nightjar.mast.baseline.stats.TestTimes.MINUTE
import dev.nightjar.mast.baseline.stats.TestTimes.T0
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Test

/** Travel past the key cap, and a SIM with no SIM row, never cost saved history or rewrites. */
@OptIn(ExperimentalCoroutinesApi::class)
class EvictionMergeTest {

    private val clusterB: BaselineKey =
        TestKeys.key(BaselineMetric.SI_REREADS_PER_HOUR, sim = SIM_A, cluster = "lte:001-01:enb:2")
    private val clusterC: BaselineKey =
        TestKeys.key(BaselineMetric.SI_REREADS_PER_HOUR, sim = SIM_A, cluster = "lte:001-01:enb:3")
    private val at = T0 + 10 * HOUR

    private fun FakeBaselinePersistence.bin10(key: BaselineKey): StoredBin = rowsOf(key.iccidHash)
        .single { it.metric == key.metric.key && it.areaKey == (key.clusterKey ?: "") && it.bin == 10 }

    private fun StoredBin.countSum(): Long = checkNotNull(BinCodec.decode(stats)).counts.sum()

    @Test
    fun `a key back after an eviction keeps its saved weeks`() = runTest {
        val h = StoreHarness(statsConfig = BaselineConfig(maxKeys = 2))
        h.store.start(setOf(SIM_A))
        h.seedRereads(rereadsA)
        h.store.save()
        assertThat(h.db.bin10(rereadsA).countSum()).isEqualTo(12L)
        h.store.addCount(clusterB, at)
        h.store.save()
        h.store.addCount(clusterC, at)
        h.store.save()
        assertThat(h.stats.keys()).doesNotContain(rereadsA)

        h.store.addCount(rereadsA, at, 1L)
        val result = h.store.save()

        // Only the changed bin is written, and it holds the saved weeks plus the new sample.
        assertThat(result).isEqualTo(SaveResult.Saved(rows = 1, pending = 0))
        assertThat(h.db.bin10(rereadsA).countSum()).isEqualTo(13L)
        assertThat(h.db.rowsOf(SIM_A).count { it.areaKey.isEmpty() }).isEqualTo(168)
        assertThat(h.stats.baseline(rereadsA).summary).isNotNull()
        assertThat(h.store.counters().loadFailures).isEqualTo(0L)
    }

    @Test
    fun `the saver merges a key that came back before its batch is full`() = runTest {
        val h = StoreHarness(statsConfig = BaselineConfig(maxKeys = 1))
        h.store.start(setOf(SIM_A))
        h.seedRereads(rereadsA)
        h.store.save()
        h.store.addCount(clusterB, at)
        h.store.save()
        assertThat(h.stats.keys()).containsExactly(clusterB)
        backgroundScope.launch { h.store.runSaver() }
        runCurrent()
        val writes = h.db.upsertCalls

        h.store.addCount(rereadsA, at, 1L)
        runCurrent()

        // No save ran, but the saved weeks are back in memory, so queries answer from them.
        assertThat(h.db.upsertCalls).isEqualTo(writes)
        assertThat(h.stats.baseline(rereadsA).summary).isNotNull()
        assertThat(h.stats.freshKeys()).isEqualTo(0)
    }

    @Test
    fun `a failed read of a key that came back writes nothing of it until a read works`() = runTest {
        val h = StoreHarness(statsConfig = BaselineConfig(maxKeys = 1))
        h.store.start(setOf(SIM_A))
        h.seedRereads(rereadsA)
        h.store.save()
        h.store.addCount(clusterB, at)
        h.store.save()
        val saved = h.db.bin10(rereadsA)
        h.store.addCount(rereadsA, at, 1L)
        h.db.failLoads = 1

        assertThat(h.store.save()).isEqualTo(SaveResult.NothingToSave(pending = 0))
        assertThat(h.db.bin10(rereadsA)).isEqualTo(saved)
        assertThat(h.store.counters().loadFailures).isEqualTo(1L)

        assertThat(h.store.save()).isEqualTo(SaveResult.Saved(rows = 1, pending = 0))
        assertThat(h.db.bin10(rereadsA).countSum()).isEqualTo(13L)
    }

    @Test
    fun `a start restores the most recent keys and never evicts one it restored`() = runTest {
        val h = StoreHarness()
        h.store.start(setOf(SIM_A))
        for (key in listOf(rereadsA, clusterB, clusterC)) {
            h.store.addExposure(key, at, at + 30 * MINUTE)
            h.store.save()
            h.clock.advance(MINUTE)
        }
        val next = h.restart(statsConfig = BaselineConfig(maxKeys = 2))

        val start = next.store.start(setOf(SIM_A))

        assertThat(next.stats.keys()).containsExactly(clusterC, clusterB).inOrder()
        assertThat(start.tally.restored).isEqualTo(2)
        assertThat(start.tally.deferred).isEqualTo(1)
        assertThat(next.stats.counters().evictedKeys).isEqualTo(0L)

        // The deferred key merges its saved row when it comes back.
        next.store.addCount(rereadsA, at, 5L)
        next.store.save()
        val record = checkNotNull(BinCodec.decode(next.db.bin10(rereadsA).stats))
        assertThat(record.counts.sum()).isEqualTo(5L)
        assertThat(record.exposures.sum()).isEqualTo(30 * MINUTE)
    }

    @Test
    fun `a second start never merges a row that this process saved`() = runTest {
        val h = StoreHarness()
        h.store.start(setOf(SIM_A))
        h.store.addCount(rereadsA, at, 3L)
        h.store.save()

        val again = h.store.start(setOf(SIM_A))

        assertThat(again.tally.alreadyRestored).isEqualTo(1)
        val inMemory = checkNotNull(BinCodec.decode(h.stats.savedBins(rereadsA).single().data))
        assertThat(inMemory.counts.sum()).isEqualTo(3L)
        assertThat(h.store.save()).isEqualTo(SaveResult.NothingToSave(pending = 0))
        assertThat(h.db.bin10(rereadsA).countSum()).isEqualTo(3L)
    }

    @Test
    fun `an import never replaces the saved bins of an evicted key`() = runTest {
        val source = StoreHarness()
        source.store.start(setOf(SIM_A))
        source.store.addCount(rereadsA, at, 100L)
        val data = source.store.export().data
        val h = StoreHarness(statsConfig = BaselineConfig(maxKeys = 1))
        h.store.start(setOf(SIM_A))
        h.seedRereads(rereadsA)
        h.store.save()
        h.store.addCount(clusterB, at)
        h.store.save()
        val saved = h.db.bin10(rereadsA)

        val result = h.store.import(data) as ImportResult.Imported

        assertThat(result.restore.alreadyRestored).isEqualTo(1)
        assertThat(result.restore.restored).isEqualTo(0)
        assertThat(h.db.bin10(rereadsA)).isEqualTo(saved)
    }

    @Test
    fun `a SIM with no SIM row waits alone and the other bins are not written again`() = runTest {
        val h = StoreHarness()
        h.db.simsWithoutRow += SIM_B
        h.store.start(setOf(SIM_A, SIM_B))
        h.store.addCount(rereadsA, at)
        h.store.addCount(rereadsB, at)

        assertThat(h.store.save()).isEqualTo(SaveResult.Saved(rows = 1, pending = 1))
        assertThat(h.store.counters().saveFailures).isEqualTo(0L)

        h.store.addCount(rereadsA, at - HOUR)
        assertThat(h.store.save()).isEqualTo(SaveResult.Saved(rows = 1, pending = 1))
        // The second write holds the new bin of SIM A and the waiting bin of SIM B, not the first bin again.
        assertThat(h.db.upsertSizes).containsExactly(2, 2).inOrder()

        assertThat(h.store.save()).isEqualTo(SaveResult.NothingToSave(pending = 1))

        h.db.simsWithoutRow.clear()
        assertThat(h.store.save()).isEqualTo(SaveResult.Saved(rows = 1, pending = 0))
        assertThat(h.db.rowsOf(SIM_B)).hasSize(1)
        assertThat(h.db.rowsOf(SIM_A)).hasSize(2)
    }
}
