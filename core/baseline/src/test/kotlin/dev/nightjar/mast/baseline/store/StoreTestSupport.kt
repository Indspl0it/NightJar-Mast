package dev.nightjar.mast.baseline.store

import dev.nightjar.mast.baseline.stats.BaselineConfig
import dev.nightjar.mast.baseline.stats.BaselineKey
import dev.nightjar.mast.baseline.stats.BaselineMetric
import dev.nightjar.mast.baseline.stats.BaselineStats
import dev.nightjar.mast.baseline.stats.TestClock
import dev.nightjar.mast.baseline.stats.TestKeys
import dev.nightjar.mast.baseline.stats.TestTimes.HOUR
import dev.nightjar.mast.baseline.stats.TestTimes.MINUTE
import dev.nightjar.mast.baseline.stats.TestTimes.T0
import dev.nightjar.mast.baseline.stats.TestTimes.T0_WEEK
import dev.nightjar.mast.baseline.stats.TestTimes.weekStart
import dev.nightjar.mast.baseline.stats.newStats

/** Monday 10:30 UTC of the test week. Kept weeks: the test week and the three before it. */
internal const val NOW: Long = T0 + 10 * HOUR + 30 * MINUTE

internal const val SIM_A: String = TestKeys.SIM_A
internal const val SIM_B: String = TestKeys.SIM_B

internal val rereadsA: BaselineKey = TestKeys.key(BaselineMetric.SI_REREADS_PER_HOUR, sim = SIM_A)
internal val rereadsB: BaselineKey = TestKeys.key(BaselineMetric.SI_REREADS_PER_HOUR, sim = SIM_B)
internal val crashesA: BaselineKey = TestKeys.key(BaselineMetric.CRASHES_PER_WEEK, sim = SIM_A)
internal val rereadsClusterA: BaselineKey =
    TestKeys.key(BaselineMetric.SI_REREADS_PER_HOUR, sim = SIM_A, cluster = "lte:001-01:enb:1")

/** One statistics engine, one store and one fake database that share a test clock. */
internal class StoreHarness(
    val clock: TestClock = TestClock(NOW),
    val db: FakeBaselinePersistence = FakeBaselinePersistence(),
    statsConfig: BaselineConfig = BaselineConfig(),
    storeConfig: BaselineStoreConfig = BaselineStoreConfig(),
    val held: FakeHeldPersistence? = null,
) {
    val stats: BaselineStats = newStats(clock, statsConfig)
    val store: BaselineStore =
        BaselineStore(stats, db, nowMs = { clock.nowMs }, config = storeConfig, heldPersistence = held)

    /** A new process on the same database and clock: memory starts empty. */
    fun restart(
        storeConfig: BaselineStoreConfig = BaselineStoreConfig(),
        statsConfig: BaselineConfig = BaselineConfig(),
    ): StoreHarness = StoreHarness(clock, db, statsConfig = statsConfig, storeConfig = storeConfig, held = held)

    /** Full exposure for the three past weeks, plus pages on Monday 10:00 of each of them. */
    fun seedRereads(key: BaselineKey = rereadsA) {
        store.addExposure(key, weekStart(T0_WEEK - 3), T0)
        for (w in 1..3) store.addCount(key, weekStart(T0_WEEK - w) + 10 * HOUR, 2L * w)
    }
}

/** A copy of this row with other fields. */
internal fun StoredBin.copyWith(
    iccidHash: String = this.iccidHash,
    plmn: String = this.plmn,
    metric: String = this.metric,
    areaKey: String = this.areaKey,
    bin: Int = this.bin,
    stats: ByteArray = this.stats,
    updatedMs: Long = this.updatedMs,
): StoredBin = StoredBin(iccidHash, plmn, metric, areaKey, bin, stats, learningState, learningDays, updatedMs)
