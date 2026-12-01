package dev.nightjar.mast.baseline.stats

import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.baseline.stats.TestTimes.HOUR
import dev.nightjar.mast.baseline.stats.TestTimes.T0
import org.junit.Test

class EvictionAndCheckTest {

    private val clock = TestClock(T0 + 10 * HOUR + 30 * TestTimes.MINUTE)
    private val a = TestKeys.key(BaselineMetric.SI_REREADS_PER_HOUR, cluster = "lte:001-01:enb:1")
    private val b = TestKeys.key(BaselineMetric.SI_REREADS_PER_HOUR, cluster = "lte:001-01:enb:2")
    private val c = TestKeys.key(BaselineMetric.SI_REREADS_PER_HOUR, cluster = "lte:001-01:enb:3")
    private val d = TestKeys.key(BaselineMetric.SI_REREADS_PER_HOUR, cluster = "lte:001-01:enb:4")
    private val at = T0 + 10 * HOUR

    @Test
    fun `a key made by a sample is unchecked and its bins are not taken until checked`() {
        val stats = newStats(clock)
        stats.addCount(a, at)

        assertThat(stats.freshKeys()).isEqualTo(1)
        assertThat(stats.isChecked(BinRef(a, 10))).isFalse()
        assertThat(stats.uncheckedDirtyBins { true }).containsExactly(BinRef(a, 10))
        assertThat(stats.takeDirty()).isEmpty()
        // A store that has not checked these keys takes no unchecked bin: they stay held back.
        assertThat(stats.takeDirty { false }).isEmpty()

        stats.markChecked(BinRef(a, 10))

        assertThat(stats.uncheckedDirtyBins { true }).isEmpty()
        assertThat(stats.takeDirty().map { it.key to it.bin }).containsExactly(a to 10)
        stats.clearFreshKeys()
        assertThat(stats.freshKeys()).isEqualTo(0)
    }

    @Test
    fun `unchecked bins are taken when the store asks for them`() {
        val stats = newStats(clock)
        stats.addCount(a, at)

        assertThat(stats.takeDirty { it == a }.map { it.key }).containsExactly(a)
        assertThat(stats.takeDirty { true }).isEmpty()
    }

    @Test
    fun `eviction takes the oldest key with no unsaved change first`() {
        val stats = newStats(clock, BaselineConfig(maxKeys = 2))
        stats.addCount(a, at)
        stats.addCount(b, at)
        // Only b is saved: a still holds an unsaved change and is the oldest.
        stats.markChecked(BinRef(b, 10))
        stats.takeDirty()

        stats.addCount(c, at)

        assertThat(stats.keys()).containsExactly(a, c).inOrder()
        assertThat(stats.counters().evictedKeys).isEqualTo(1L)
        assertThat(stats.counters().evictedUnsavedKeys).isEqualTo(0L)

        // Every held key has unsaved changes now: the oldest goes, and it is counted.
        stats.addCount(d, at)

        assertThat(stats.keys()).containsExactly(c, d).inOrder()
        assertThat(stats.counters().evictedUnsavedKeys).isEqualTo(1L)
    }

    @Test
    fun `a restore pass never evicts a key it restored and defers the rest`() {
        val source = newStats(clock)
        source.addCount(a, at, 3L)
        source.addCount(b, at, 4L)
        val rows = source.savedBins(a) + source.savedBins(b)
        val stats = newStats(clock, BaselineConfig(maxKeys = 1))
        val protect = HashSet<BaselineKey>()

        val results = stats.restoreBatch(rows, protect)

        assertThat(results).containsExactly(RestoreResult.RESTORED, RestoreResult.DEFERRED).inOrder()
        assertThat(stats.keys()).containsExactly(a)
        assertThat(protect).containsExactly(a)
        assertThat(stats.counters().evictedKeys).isEqualTo(0L)
        assertThat(stats.counters().deferredRestores).isEqualTo(1L)
        assertThat(stats.isChecked(BinRef(a, 10))).isTrue()
    }

    @Test
    fun `a restore pass may evict keys that an earlier pass restored`() {
        val source = newStats(clock)
        source.addCount(a, at, 3L)
        source.addCount(b, at, 4L)
        val stats = newStats(clock, BaselineConfig(maxKeys = 1))
        stats.restoreBatch(source.savedBins(a), HashSet())

        val results = stats.restoreBatch(source.savedBins(b), HashSet())

        assertThat(results).containsExactly(RestoreResult.RESTORED)
        assertThat(stats.keys()).containsExactly(b)
        assertThat(stats.counters().evictedUnsavedKeys).isEqualTo(0L)
    }

    @Test
    fun `a row of the store on a checked bin is not merged twice`() {
        val stats = newStats(clock)
        stats.addCount(a, at, 3L)
        stats.markChecked(BinRef(a, 10))
        val saved = stats.takeDirty().single()

        // A later start reads the row that this memory saved.
        assertThat(stats.restore(saved, fromStore = true)).isEqualTo(RestoreResult.ALREADY_RESTORED)
        assertThat(stats.records(a).getValue(10).counts.sum()).isEqualTo(3L)
    }

    @Test
    fun `a key back after an eviction merges its saved row once`() {
        val stats = newStats(clock, BaselineConfig(maxKeys = 1))
        stats.addCount(a, at, 3L)
        stats.markChecked(BinRef(a, 10))
        val saved = stats.takeDirty().single()
        stats.addCount(b, at)
        assertThat(stats.keys()).containsExactly(b)

        stats.addCount(a, at, 2L)
        assertThat(stats.restore(saved, fromStore = true)).isEqualTo(RestoreResult.RESTORED)
        stats.markChecked(BinRef(a, 10))

        assertThat(stats.records(a).getValue(10).counts.sum()).isEqualTo(5L)
        assertThat(stats.restore(saved, fromStore = true)).isEqualTo(RestoreResult.ALREADY_RESTORED)
        assertThat(stats.records(a).getValue(10).counts.sum()).isEqualTo(5L)
    }

    @Test
    fun `an imported bin that is not checked still takes its saved row once`() {
        val source = newStats(clock)
        source.addCount(a, at, 7L)
        val imported = source.savedBins(a).single()
        val stats = newStats(clock)
        val stored = newStats(clock).also { it.addCount(a, at - TestTimes.WEEK, 2L) }.savedBins(a).single()

        assertThat(stats.restore(imported)).isEqualTo(RestoreResult.RESTORED)
        assertThat(stats.restore(stored, fromStore = true)).isEqualTo(RestoreResult.RESTORED)
        assertThat(stats.isChecked(BinRef(a, 10))).isTrue()
        assertThat(stats.records(a).getValue(10).counts.sum()).isEqualTo(9L)
    }
}
