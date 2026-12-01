package dev.nightjar.mast.baseline.stats

import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.baseline.stats.TestTimes.HOUR
import dev.nightjar.mast.baseline.stats.TestTimes.MINUTE
import dev.nightjar.mast.baseline.stats.TestTimes.T0
import dev.nightjar.mast.baseline.stats.TestTimes.T0_WEEK
import dev.nightjar.mast.baseline.stats.TestTimes.WEEK
import dev.nightjar.mast.baseline.stats.TestTimes.weekStart
import org.junit.Test
import java.nio.ByteBuffer
import java.util.zip.CRC32

class BinCodecTest {

    private val clock = TestClock(T0 + 10 * HOUR + 30 * MINUTE)
    private val rereads = TestKeys.rereads

    private fun seeded(): BaselineStats {
        val stats = newStats(clock)
        stats.addExposure(rereads, weekStart(T0_WEEK - 3), T0)
        listOf(2L, 4L, 6L).forEachIndexed { i, n ->
            stats.addCount(rereads, weekStart(T0_WEEK - 3 + i) + 10 * HOUR + MINUTE, n)
        }
        return stats
    }

    /** Builds an encoded bin by hand, with a valid checksum. */
    private fun blob(
        weeks: LongArray,
        counts: LongArray,
        exposures: LongArray,
        ewma: Double = Double.NaN,
        ewmaWeek: Long = Long.MIN_VALUE,
        version: Byte = 1,
    ): ByteArray {
        val buffer = ByteBuffer.allocate(BinCodec.SIZE)
        buffer.put(0x42.toByte()).put(version)
        for (j in 0 until 4) buffer.putLong(weeks[j]).putLong(counts[j]).putLong(exposures[j])
        buffer.putDouble(ewma).putLong(ewmaWeek)
        val crc = CRC32().apply { update(buffer.array(), 0, BinCodec.SIZE - 4) }
        buffer.putInt(crc.value.toInt())
        return buffer.array()
    }

    private val empty = Long.MIN_VALUE

    @Test
    fun `encoded bin decodes to the same slots`() {
        val stats = seeded()
        val saved = stats.savedBins(rereads).first { it.bin == 10 }
        assertThat(saved.data).hasLength(BinCodec.SIZE)
        val record = checkNotNull(BinCodec.decode(saved.data))
        val slot2966 = Math.floorMod(T0_WEEK - 3, 4L).toInt()
        assertThat(record.weeks[slot2966]).isEqualTo(T0_WEEK - 3)
        assertThat(record.counts[slot2966]).isEqualTo(2L)
        assertThat(record.exposures[slot2966]).isEqualTo(HOUR)
    }

    @Test
    fun `damaged or foreign data is rejected without a crash`() {
        val good = seeded().savedBins(rereads).first().data
        val flipped = good.copyOf().also { it[10] = (it[10].toInt() xor 1).toByte() }
        assertThat(BinCodec.decode(flipped)).isNull()
        assertThat(BinCodec.decode(good.copyOf(good.size - 1))).isNull()
        assertThat(BinCodec.decode(ByteArray(0))).isNull()
        assertThat(BinCodec.decode(ByteArray(BinCodec.SIZE))).isNull()
    }

    @Test
    fun `checksummed data with bad values is rejected`() {
        val weeks = longArrayOf(empty, empty, empty, empty)
        val zeros = LongArray(4)
        // A valid empty bin decodes.
        assertThat(BinCodec.decode(blob(weeks, zeros, zeros))).isNotNull()
        // Week 2968 belongs to position 0, not position 1.
        assertThat(BinCodec.decode(blob(longArrayOf(empty, 2968L, empty, empty), zeros, zeros))).isNull()
        // A negative count.
        assertThat(BinCodec.decode(blob(longArrayOf(2968L, empty, empty, empty), longArrayOf(-1, 0, 0, 0), zeros))).isNull()
        // An empty slot with data.
        assertThat(BinCodec.decode(blob(weeks, longArrayOf(1, 0, 0, 0), zeros))).isNull()
        // An average without its week, and a week without its average.
        assertThat(BinCodec.decode(blob(weeks, zeros, zeros, ewma = 1.0))).isNull()
        assertThat(BinCodec.decode(blob(weeks, zeros, zeros, ewmaWeek = 2968L))).isNull()
        assertThat(BinCodec.decode(blob(weeks, zeros, zeros, ewma = Double.POSITIVE_INFINITY, ewmaWeek = 2968L))).isNull()
        assertThat(BinCodec.decode(blob(weeks, zeros, zeros, ewma = -1.0, ewmaWeek = 2968L))).isNull()
        // An unknown version.
        assertThat(BinCodec.decode(blob(weeks, zeros, zeros, version = 2))).isNull()
    }

    @Test
    fun `saved bins restore the same baseline after a restart`() {
        val before = seeded()
        val saved = before.takeDirty { true }
        assertThat(saved).hasSize(168)
        val after = newStats(clock)
        saved.forEach { assertThat(after.restore(it)).isEqualTo(RestoreResult.RESTORED) }
        val view = after.baseline(rereads)
        assertThat(view.summary).isEqualTo(before.baseline(rereads).summary)
        assertThat(view.tail(10.0)).isEqualTo(before.baseline(rereads).tail(10.0))
    }

    @Test
    fun `the same bin is never restored twice`() {
        val saved = seeded().savedBins(rereads).first { it.bin == 10 }
        val after = newStats(clock)
        assertThat(after.restore(saved)).isEqualTo(RestoreResult.RESTORED)
        assertThat(after.restore(saved)).isEqualTo(RestoreResult.ALREADY_RESTORED)
        val slot = Math.floorMod(T0_WEEK - 3, 4L).toInt()
        assertThat(after.records(rereads).getValue(10).counts[slot]).isEqualTo(2L)
    }

    @Test
    fun `restore merges with samples that came in first`() {
        val saved = seeded().savedBins(rereads).first { it.bin == 10 }
        val after = newStats(clock)
        // One more page in week 2968 arrives before the restore.
        after.addCount(rereads, weekStart(T0_WEEK - 1) + 10 * HOUR + 30 * MINUTE, 1)
        assertThat(after.restore(saved)).isEqualTo(RestoreResult.RESTORED)
        val slot = Math.floorMod(T0_WEEK - 1, 4L).toInt()
        val record = after.records(rereads).getValue(10)
        assertThat(record.counts[slot]).isEqualTo(7L)
        assertThat(record.exposures[slot]).isEqualTo(HOUR)
    }

    @Test
    fun `restore keeps the later week and ignores saved future weeks`() {
        val after = newStats(clock)
        val at = weekStart(T0_WEEK - 1) + 10 * HOUR
        after.addExposure(rereads, at, at + HOUR)
        after.addCount(rereads, at + MINUTE, 9)
        // Saved: week 2964 (older, same position as 2968) and week 2973 (future, position 1).
        val saved = blob(
            weeks = longArrayOf(T0_WEEK - 5, T0_WEEK + 4, empty, empty),
            counts = longArrayOf(50, 70, 0, 0),
            exposures = longArrayOf(HOUR, HOUR, 0, 0),
        )
        assertThat(Math.floorMod(T0_WEEK - 5, 4L)).isEqualTo(0L)
        assertThat(Math.floorMod(T0_WEEK + 4, 4L)).isEqualTo(1L)
        assertThat(after.restore(SavedBin(rereads, 10, saved))).isEqualTo(RestoreResult.RESTORED)
        val record = after.records(rereads).getValue(10)
        assertThat(record.weeks[0]).isEqualTo(T0_WEEK - 1)
        assertThat(record.counts[0]).isEqualTo(9L)
        assertThat(record.weeks[1]).isEqualTo(empty)
        assertThat(record.counts.toList()).containsExactly(9L, 0L, 0L, 0L).inOrder()
    }

    @Test
    fun `bad restores are rejected and counted`() {
        val stats = newStats(clock)
        val good = seeded().savedBins(rereads).first { it.bin == 10 }
        assertThat(stats.restore(SavedBin(rereads, 168, good.data))).isEqualTo(RestoreResult.REJECTED)
        assertThat(stats.restore(SavedBin(rereads, -1, good.data))).isEqualTo(RestoreResult.REJECTED)
        assertThat(stats.restore(SavedBin(TestKeys.crashes, 0, good.data))).isEqualTo(RestoreResult.REJECTED)
        assertThat(stats.restore(SavedBin(rereads, 10, ByteArray(3)))).isEqualTo(RestoreResult.REJECTED)
        // A ratio bin with more successes than trials.
        val ratio = blob(longArrayOf(2968L, empty, empty, empty), longArrayOf(5, 0, 0, 0), longArrayOf(2, 0, 0, 0))
        assertThat(stats.restore(SavedBin(TestKeys.exposure, 10, ratio))).isEqualTo(RestoreResult.REJECTED)
        assertThat(stats.counters().rejectedRestores).isEqualTo(5L)
        assertThat(stats.keys()).isEmpty()
    }

    @Test
    fun `weekly metric saves its one bin as the global bin`() {
        val stats = newStats(clock)
        val start = weekStart(T0_WEEK - 1)
        stats.addExposure(TestKeys.crashes, start, start + WEEK)
        stats.addCount(TestKeys.crashes, start + HOUR, 2)
        val saved = stats.takeDirty { true }.single()
        assertThat(saved.bin).isEqualTo(SavedBin.GLOBAL_BIN)
        val after = newStats(clock)
        assertThat(after.restore(saved)).isEqualTo(RestoreResult.RESTORED)
        assertThat(after.records(TestKeys.crashes).keys).containsExactly(SavedBin.GLOBAL_BIN)
    }

    @Test
    fun `take dirty returns only bins changed since the last call`() {
        val stats = seeded()
        assertThat(stats.takeDirty { true }).isNotEmpty()
        assertThat(stats.takeDirty { true }).isEmpty()
        stats.addCount(rereads, weekStart(T0_WEEK - 1) + 12 * HOUR, 1)
        val changed = stats.takeDirty { true }
        assertThat(changed.map { it.bin }).containsExactly(12)
        // A removed key is not saved.
        stats.addCount(rereads, weekStart(T0_WEEK - 1) + 13 * HOUR, 1)
        stats.removeKeys { true }
        assertThat(stats.takeDirty { true }).isEmpty()
    }

    @Test
    fun `saved bin copies its data`() {
        val bytes = byteArrayOf(1, 2, 3)
        val saved = SavedBin(rereads, 0, bytes)
        bytes[0] = 9
        assertThat(saved.data[0]).isEqualTo(1.toByte())
        saved.data[1] = 9
        assertThat(saved.data[1]).isEqualTo(2.toByte())
        assertThat(saved).isEqualTo(SavedBin(rereads, 0, byteArrayOf(1, 2, 3)))
        assertThat(saved.hashCode()).isEqualTo(SavedBin(rereads, 0, byteArrayOf(1, 2, 3)).hashCode())
    }
}
