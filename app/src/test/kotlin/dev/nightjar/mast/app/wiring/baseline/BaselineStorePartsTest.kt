package dev.nightjar.mast.app.wiring.baseline

import dev.nightjar.mast.baseline.stats.BaselineConfig
import dev.nightjar.mast.baseline.stats.BaselineStats
import dev.nightjar.mast.baseline.store.BaselinePersistence
import dev.nightjar.mast.baseline.store.BaselineStore
import dev.nightjar.mast.baseline.store.StoredBin
import dev.nightjar.mast.core.api.model.detection.IncidentId
import dev.nightjar.mast.core.api.model.detection.Verdict
import dev.nightjar.mast.dal.api.model.Plmn
import dev.nightjar.mast.dal.api.plugin.SimSlot
import java.time.ZoneOffset
import java.util.Optional
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlinx.coroutines.test.runTest
import nightjar.contract.v1.Confidence
import nightjar.contract.v1.IdentityRequested
import nightjar.contract.v1.IdentityType
import nightjar.contract.v1.NormalizedEvent
import nightjar.contract.v1.RrcEventObserved
import org.junit.Test

class BaselineStorePartsTest {
    private fun bin(hash: String, bin: Int, updatedMs: Long, metric: String = "si_rereads_per_hour") = StoredBin(
        iccidHash = hash,
        plmn = "001-01",
        metric = metric,
        areaKey = "",
        bin = bin,
        stats = byteArrayOf(1, 2, 3),
        learningState = "learning",
        learningDays = 1,
        updatedMs = updatedMs,
    )

    @Test
    fun `process persistence replaces, loads, deletes and reports the last update per sim`() = runTest {
        val db = ProcessBaselinePersistence()
        db.upsert(listOf(bin(SIM_A, 1, 10), bin(SIM_A, 2, 30), bin(SIM_B, 1, 20)))
        db.upsert(listOf(bin(SIM_A, 1, 40)))
        assertEquals(setOf(1 to 40L, 2 to 30L), db.load(SIM_A).map { it.bin to it.updatedMs }.toSet())
        assertEquals(mapOf(SIM_A to 40L, SIM_B to 20L), db.lastUpdates())
        assertEquals(2, db.deleteSim(SIM_A))
        assertTrue(db.load(SIM_A).isEmpty())
        assertEquals(mapOf(SIM_B to 20L), db.lastUpdates())
    }

    @Test
    fun `process persistence is bounded and counts what does not fit`() = runTest {
        val db = ProcessBaselinePersistence(maxBins = 2)
        db.upsert(listOf(bin(SIM_A, 1, 1), bin(SIM_A, 2, 1), bin(SIM_A, 3, 1)))
        db.upsert(listOf(bin(SIM_A, 1, 2)))
        assertEquals(2, db.load(SIM_A).size)
        assertEquals(1L, db.droppedBins)
    }

    /**
     * The producer through the real store: connections of an incident that closes as an attack never
     * reach the baseline; the same connections fold in when the incident closes as Info.
     */
    @Test
    fun `incident samples are dropped after an attack and folded in after info`() = runTest {
        for ((verdict, folded) in listOf(Verdict.LIKELY_ATTACK to false, Verdict.INFO to true)) {
            val stats = BaselineStats(BaselineConfig(learningDays = 1), nowMs = { NOW }, zone = { ZoneOffset.UTC })
            val store = BaselineStore(stats, ProcessBaselinePersistence(), nowMs = { NOW })
            store.start(setOf(SIM_A))
            val producer = BaselineProducer(
                sink = BaselineStoreSink(store),
                hashOf = { slot -> if (slot.index == 0) SIM_A else null },
                servingPlmn = { _, _ -> Plmn("001", "01") },
                modemSubsystems = Optional.empty(),
            )
            store.incidentOpened(SIM_A, IncidentId(1))
            producer.onEvent(setup(NOW - 3_000))
            producer.onEvent(identity(NOW - 2_000))
            producer.onEvent(setup(NOW - 1_000))
            producer.onEvent(setup(NOW - 500))
            store.incidentClosed(SIM_A, IncidentId(1), verdict)
            store.save()
            val learned = stats.keys().filter { it.metric.metric.id == "identity_exposure_per_connection" }
            assertEquals(folded, learned.isNotEmpty(), "verdict $verdict")
        }
    }

    private fun event(atMs: Long) = NormalizedEvent(
        seq = atMs,
        ts_elapsed_ns = atMs,
        ts_wall_ms = atMs,
        sim = SimSlot(0).index,
        confidence = Confidence.CONFIDENCE_HIGH,
    )

    private fun setup(atMs: Long) =
        event(atMs).copy(rrc_event_observed = RrcEventObserved(kind = RrcEventObserved.Kind.KIND_CONNECTION_SETUP))

    private fun identity(atMs: Long) =
        event(atMs).copy(identity_requested = IdentityRequested(identity_type = IdentityType.IDENTITY_TYPE_IMSI))

    private companion object {
        const val SIM_A = "aaaa456789abcdef0123456789abcdef"
        const val SIM_B = "bbbb456789abcdef0123456789abcdef"

        /** Monday 2026-11-23 10:30 UTC. */
        const val NOW = 1_795_392_000_000L + 10 * 3_600_000L + 30 * 60_000L
    }
}

/** An in-memory persistence for the tests. Bounded: a bin over [maxBins] is counted in [droppedBins]. */
internal class ProcessBaselinePersistence(private val maxBins: Int = DEFAULT_MAX_BINS) : BaselinePersistence {
    private data class Key(val hash: String, val plmn: String, val metric: String, val area: String, val bin: Int)

    private val lock = Any()
    private val bins = HashMap<Key, StoredBin>()

    /** Bins that did not fit. */
    @Volatile
    var droppedBins: Long = 0L
        private set

    override suspend fun upsert(bins: List<StoredBin>): Unit = synchronized(lock) {
        for (bin in bins) {
            val key = Key(bin.iccidHash, bin.plmn, bin.metric, bin.areaKey, bin.bin)
            if (key !in this.bins && this.bins.size >= maxBins) {
                droppedBins++
                continue
            }
            this.bins[key] = bin
        }
    }

    override suspend fun load(iccidHash: String): List<StoredBin> = synchronized(lock) {
        bins.values.filter { it.iccidHash == iccidHash }
    }

    override suspend fun deleteSim(iccidHash: String): Int = synchronized(lock) {
        val doomed = bins.keys.filter { it.hash == iccidHash }
        doomed.forEach { bins.remove(it) }
        doomed.size
    }

    override suspend fun lastUpdates(): Map<String, Long> = synchronized(lock) {
        bins.values.groupBy { it.iccidHash }.mapValues { (_, list) -> list.maxOf { it.updatedMs } }
    }

    companion object {
        /** Two SIMs, a few networks and every metric bin fit with room to spare. */
        const val DEFAULT_MAX_BINS: Int = 65_536
    }
}
