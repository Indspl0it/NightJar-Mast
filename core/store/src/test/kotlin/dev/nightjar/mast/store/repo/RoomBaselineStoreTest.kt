package dev.nightjar.mast.store.repo

import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.core.api.model.entity.BaselineSnapshot
import dev.nightjar.mast.dal.api.plugin.SimSlot
import dev.nightjar.mast.store.api.BaselineRow
import dev.nightjar.mast.store.api.Blob
import dev.nightjar.mast.store.api.SimRow
import dev.nightjar.mast.store.db.NightJarDatabase
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import kotlin.test.assertFailsWith

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class RoomBaselineStoreTest {
    private lateinit var db: NightJarDatabase
    private lateinit var store: RoomBaselineStore

    @Before
    fun setUp() {
        db = NightJarDatabase.buildInMemory(RuntimeEnvironment.getApplication())
        store = RoomBaselineStore(db)
    }

    @After
    fun tearDown() = db.close()

    private suspend fun addSim(hash: String, slot: Int?): Long = db.eventDao().upsertSim(
        SimRow(iccidHash = hash, slot = slot, chipColor = "sim_a", firstSeenMs = 0L, lastSeenMs = 0L),
    )

    private fun snapshot(
        sim: SimSlot = SimSlot(0),
        plmn: String = "001-01",
        metric: String = "si_rereads_per_hour",
        areaKey: String = "",
        bin: Int = BaselineSnapshot.GLOBAL_BIN,
        stats: Map<String, Double> = mapOf("median" to 4.0, "mad" to 1.5),
        updatedMs: Long = 1_000L,
    ) = BaselineSnapshot(
        sim = sim,
        plmn = plmn,
        metric = metric,
        areaKey = areaKey,
        bin = bin,
        stats = stats,
        learningState = "learning",
        learningDays = 3,
        updatedMs = updatedMs,
    )

    @Test
    fun `put then get gives the same snapshot`() = runTest {
        addSim("hash-a", slot = 0)
        val value = snapshot(areaKey = "cluster-1", bin = 42)

        store.put(value)

        assertThat(store.get(SimSlot(0), "001-01", "si_rereads_per_hour", "cluster-1", 42)).isEqualTo(value)
        assertThat(store.get(SimSlot(0), "001-01", "si_rereads_per_hour", "cluster-1", 41)).isNull()
        assertThat(store.get(SimSlot(1), "001-01", "si_rereads_per_hour", "cluster-1", 42)).isNull()
    }

    @Test
    fun `put replaces the snapshot with the same key`() = runTest {
        addSim("hash-a", slot = 0)
        store.put(snapshot(stats = mapOf("median" to 1.0)))
        val newer = snapshot(stats = mapOf("median" to 9.0, "ewma" to 2.0), updatedMs = 2_000L)

        store.put(newer)

        assertThat(store.get(SimSlot(0), "001-01", "si_rereads_per_hour", "", BaselineSnapshot.GLOBAL_BIN))
            .isEqualTo(newer)
        assertThat(store.forMetric(SimSlot(0), "si_rereads_per_hour")).containsExactly(newer)
    }

    @Test
    fun `forMetric gives every network of one SIM for one metric in order`() = runTest {
        addSim("hash-a", slot = 0)
        addSim("hash-b", slot = 1)
        val b = snapshot(plmn = "001-02", bin = 3)
        val a2 = snapshot(plmn = "001-01", bin = 5)
        val a1 = snapshot(plmn = "001-01", bin = 1)
        store.put(b)
        store.put(a2)
        store.put(a1)
        store.put(snapshot(metric = "rejects_per_hour"))
        store.put(snapshot(sim = SimSlot(1)))

        assertThat(store.forMetric(SimSlot(0), "si_rereads_per_hour")).containsExactly(a1, a2, b).inOrder()
        assertThat(store.forMetric(SimSlot(0), "unknown_metric")).isEmpty()
        assertThat(store.forMetric(SimSlot.DEVICE, "si_rereads_per_hour")).isEmpty()
    }

    @Test
    fun `resetForIccidHash removes only the baselines of that SIM card`() = runTest {
        addSim("hash-a", slot = 0)
        addSim("hash-b", slot = 1)
        store.put(snapshot(bin = 1))
        store.put(snapshot(bin = 2))
        val other = snapshot(sim = SimSlot(1))
        store.put(other)

        assertThat(store.resetForIccidHash("hash-a")).isEqualTo(2)

        assertThat(store.forMetric(SimSlot(0), "si_rereads_per_hour")).isEmpty()
        assertThat(store.forMetric(SimSlot(1), "si_rereads_per_hour")).containsExactly(other)
        assertThat(store.resetForIccidHash("hash-a")).isEqualTo(0)
        assertThat(store.resetForIccidHash("hash-unknown")).isEqualTo(0)
    }

    @Test
    fun `a baseline stays with its SIM card when the card moves to the other slot`() = runTest {
        addSim("hash-a", slot = 0)
        val value = snapshot()
        store.put(value)

        addSim("hash-a", slot = 1)

        assertThat(store.forMetric(SimSlot(0), "si_rereads_per_hour")).isEmpty()
        assertThat(store.forMetric(SimSlot(1), "si_rereads_per_hour")).containsExactly(value.copy(sim = SimSlot(1)))
    }

    @Test
    fun `put refuses the device and a slot with no known SIM card and stores nothing`() = runTest {
        assertFailsWith<IllegalArgumentException> { store.put(snapshot(sim = SimSlot.DEVICE)) }
        assertFailsWith<IllegalStateException> { store.put(snapshot(sim = SimSlot(0))) }

        addSim("hash-a", slot = 0)
        assertThat(store.forMetric(SimSlot(0), "si_rereads_per_hour")).isEmpty()
    }

    @Test
    fun `put refuses statistics that the column cannot hold`() = runTest {
        addSim("hash-a", slot = 0)
        val tooMany = (0..BaselineStatsCodec.MAX_ENTRIES).associate { "k$it" to it.toDouble() }

        assertFailsWith<IllegalArgumentException> { store.put(snapshot(stats = tooMany)) }
        assertFailsWith<IllegalArgumentException> { store.put(snapshot(stats = mapOf("" to 1.0))) }
        assertThat(store.forMetric(SimSlot(0), "si_rereads_per_hour")).isEmpty()
    }

    @Test
    fun `a row with corrupt statistics reads as no baseline`() = runTest {
        val simId = addSim("hash-a", slot = 0)
        db.baselineDao().upsert(
            BaselineRow(
                simId = simId,
                plmn = "001-01",
                metric = "si_rereads_per_hour",
                bin = BaselineRow.GLOBAL_BIN,
                stats = Blob.of(byteArrayOf(9, 9, 9)),
                learningState = "ready",
                learningDays = 14,
                updatedMs = 1L,
            ),
        )

        assertThat(store.get(SimSlot(0), "001-01", "si_rereads_per_hour", "", BaselineSnapshot.GLOBAL_BIN)).isNull()
        assertThat(store.forMetric(SimSlot(0), "si_rereads_per_hour")).isEmpty()
    }

    @Test
    fun `the statistics codec round-trips and gives the same bytes for the same map`() {
        val stats = mapOf("mad" to 0.25, "median" to -3.5, "count" to 1e9, "nan" to Double.NaN, "größe" to 2.0)

        val bytes = BaselineStatsCodec.encode(stats)

        assertThat(BaselineStatsCodec.decode(bytes)).isEqualTo(stats)
        assertThat(BaselineStatsCodec.encode(LinkedHashMap(stats.entries.reversed().associate { it.toPair() })))
            .isEqualTo(bytes)
        assertThat(BaselineStatsCodec.decode(BaselineStatsCodec.encode(emptyMap()))).isEmpty()
    }

    @Test
    fun `the statistics codec refuses malformed bytes without throwing`() {
        val good = BaselineStatsCodec.encode(mapOf("a" to 1.0))

        assertThat(BaselineStatsCodec.decode(ByteArray(0))).isNull()
        assertThat(BaselineStatsCodec.decode(byteArrayOf(2, 0, 0))).isNull()
        assertThat(BaselineStatsCodec.decode(good.copyOf(good.size - 1))).isNull()
        assertThat(BaselineStatsCodec.decode(good + 0.toByte())).isNull()
        assertThat(BaselineStatsCodec.decode(byteArrayOf(1, 0xFF.toByte(), 0xFF.toByte()))).isNull()
        // One entry whose key is the invalid UTF-8 byte 0xC3 alone.
        val badKey = byteArrayOf(1, 0, 1, 0, 1, 0xC3.toByte()) + ByteArray(Double.SIZE_BYTES)
        assertThat(BaselineStatsCodec.decode(badKey)).isNull()
        // Two entries with the same key.
        val entry = byteArrayOf(0, 1, 'a'.code.toByte()) + ByteArray(Double.SIZE_BYTES)
        assertThat(BaselineStatsCodec.decode(byteArrayOf(1, 0, 2) + entry + entry)).isNull()
    }
}
