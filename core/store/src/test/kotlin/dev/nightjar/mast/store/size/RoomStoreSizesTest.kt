package dev.nightjar.mast.store.size

import androidx.sqlite.db.SupportSQLiteDatabase
import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.store.api.IncidentState
import dev.nightjar.mast.store.db.NightJarDatabase
import dev.nightjar.mast.store.retention.RetentionFixture
import dev.nightjar.mast.store.retention.RetentionHolds
import kotlinx.coroutines.Dispatchers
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
class RoomStoreSizesTest {
    private lateinit var room: NightJarDatabase
    private lateinit var db: SupportSQLiteDatabase
    private lateinit var fx: RetentionFixture
    private val holds = RetentionHolds()
    private var batches = 0

    @Before
    fun setUp() {
        room = NightJarDatabase.buildInMemory(RuntimeEnvironment.getApplication())
        db = room.openHelper.writableDatabase
        fx = RetentionFixture(db)
        fx.sim(1)
    }

    @After
    fun tearDown() = room.close()

    private fun sizes(batchRows: Int = RoomStoreSizes.DEFAULT_BATCH_ROWS) =
        RoomStoreSizes({ db }, holds, Dispatchers.Unconfined, batchRows, afterBatch = { batches++ })

    private fun sample(tsMs: Long, cellKey: String? = null): Long {
        db.execSQL(
            "INSERT INTO cell_samples (ts_ms, sim_id, net_type, cell_key, screen_on) VALUES (?, 1, 'lte', ?, 1)",
            arrayOf<Any?>(tsMs, cellKey),
        )
        return lastId()
    }

    private fun neighbours(tsMs: Long): Long {
        db.execSQL(
            "INSERT INTO neighbour_reports (ts_ms, sim_id, neighbours) VALUES (?, 1, X'0102030405')",
            arrayOf<Any?>(tsMs),
        )
        return lastId()
    }

    private fun modemRate(tsMs: Long) {
        db.execSQL(
            "INSERT INTO modem_rates (ts_ms, sim_id, msg_class, count, bytes) VALUES (?, -1, 'diag_total', 10, 100)",
            arrayOf<Any?>(tsMs),
        )
    }

    private fun rateTimes(): List<Long> = db.query("SELECT ts_ms FROM modem_rates ORDER BY ts_ms").use { c ->
        buildList { while (c.moveToNext()) add(c.getLong(0)) }
    }

    private fun lastId(): Long = db.query("SELECT last_insert_rowid()").use { c ->
        c.moveToFirst()
        c.getLong(0)
    }

    private fun ids(table: String): List<Long> = db.query("SELECT id FROM `$table` ORDER BY id").use { c ->
        buildList { while (c.moveToNext()) add(c.getLong(0)) }
    }

    @Test
    fun `report gives the bytes of every recorder table and the total`() = runTest {
        sample(2_000L)
        sample(1_000L)
        fx.event(5_000L)

        val report = sizes().report()

        assertThat(report.tables.keys).containsExactlyElementsIn(RecorderTables.ALL.map { it.name }).inOrder()
        assertThat(report.tables.getValue("cell_samples").bytes).isGreaterThan(0L)
        assertThat(report.tables.getValue("cell_samples").oldestMs).isEqualTo(1_000L)
        assertThat(report.tables.getValue("events").oldestMs).isEqualTo(5_000L)
        assertThat(report.tables.getValue("modem_rate_rollups")).isEqualTo(TableUsage(0L, null))
        assertThat(report.totalBytes).isEqualTo(report.tables.values.sumOf { it.bytes })
    }

    @Test
    fun `usage adds the tables together and gives the oldest row of all`() = runTest {
        sample(3_000L)
        neighbours(1_500L)
        val store = sizes()
        val samples = store.usage(listOf("cell_samples"))
        val reports = store.usage(listOf("neighbour_reports"))

        val both = store.usage(listOf("cell_samples", "neighbour_reports", "cell_samples"))

        assertThat(both).isEqualTo(TableUsage(samples.bytes + reports.bytes, 1_500L))
        assertThat(store.usage(emptyList())).isEqualTo(TableUsage(0L, null))
    }

    @Test
    fun `a table that is not a recorder table is refused`() = runTest {
        val store = sizes()

        assertFailsWith<IllegalArgumentException> { store.usage(listOf("journal")) }
        assertFailsWith<IllegalArgumentException> { store.trimOldestUnpinned(listOf("backups"), 1_000L) }
    }

    @Test
    fun `trim deletes samples before events, even when the events are older`() = runTest {
        val oldEvent = fx.event(1_000L)
        sample(5_000L)
        sample(6_000L)
        val store = sizes()
        val sampleBytes = store.usage(listOf("cell_samples")).bytes

        val freed = store.trimOldestUnpinned(listOf("events", "cell_samples"), sampleBytes)

        assertThat(freed).isEqualTo(sampleBytes)
        assertThat(ids("cell_samples")).isEmpty()
        assertThat(ids("events")).containsExactly(oldEvent)
    }

    @Test
    fun `trim goes on to the next priority when the first one is empty`() = runTest {
        sample(5_000L)
        val event = fx.event(1_000L)
        val store = sizes()
        val all = store.usage(listOf("cell_samples", "events")).bytes

        val freed = store.trimOldestUnpinned(listOf("cell_samples", "events"), all)

        assertThat(freed).isEqualTo(all)
        assertThat(ids("cell_samples")).isEmpty()
        assertThat(fx.exists("events", event)).isFalse()
    }

    @Test
    fun `trim deletes the oldest rows first and stops when enough bytes are free`() = runTest {
        val newest = sample(9_000L)
        sample(1_000L)
        val middle = sample(5_000L)
        val store = sizes()
        val oneRow = store.usage(listOf("cell_samples")).bytes / 3

        val freed = store.trimOldestUnpinned(listOf("cell_samples"), 1L)

        assertThat(freed).isEqualTo(oneRow)
        assertThat(ids("cell_samples")).containsExactly(newest, middle)
    }

    @Test
    fun `inside one priority the oldest row of all the tables goes first`() = runTest {
        // Serving samples and modem rates have the same priority.
        val sampleId = sample(2_000L)
        modemRate(1_000L)
        modemRate(3_000L)
        val store = sizes()

        store.trimOldestUnpinned(listOf("cell_samples", "modem_rates"), 1L)

        assertThat(rateTimes()).containsExactly(3_000L)
        assertThat(ids("cell_samples")).containsExactly(sampleId)

        store.trimOldestUnpinned(listOf("cell_samples", "modem_rates"), 1L)

        assertThat(rateTimes()).containsExactly(3_000L)
        assertThat(ids("cell_samples")).isEmpty()
    }

    @Test
    fun `neighbour reports go after samples and before events`() = runTest {
        val report = neighbours(1_000L)
        val event = fx.event(500L)
        sample(9_000L)
        val store = sizes()
        val sampleBytes = store.usage(listOf("cell_samples")).bytes

        store.trimOldestUnpinned(listOf("events", "neighbour_reports", "cell_samples"), sampleBytes + 1L)

        assertThat(ids("cell_samples")).isEmpty()
        assertThat(ids("neighbour_reports")).doesNotContain(report)
        assertThat(ids("events")).containsExactly(event)
    }

    @Test
    fun `pinned rows are never deleted`() = runTest {
        val pinned = sample(2_000L)
        val free = sample(9_000L)
        fx.pin(1_500L, 2_500L)
        val store = sizes()
        val all = store.usage(listOf("cell_samples")).bytes

        val freed = store.trimOldestUnpinned(listOf("cell_samples"), all)

        assertThat(freed).isLessThan(all)
        assertThat(ids("cell_samples")).containsExactly(pinned)
        assertThat(ids("cell_samples")).doesNotContain(free)
    }

    @Test
    fun `pinned bytes count the rows under a pin and every raw frame`() = runTest {
        val store = sizes()
        assertThat(store.pinnedBytes()).isEqualTo(0L)

        sample(2_000L)
        sample(9_000L)
        assertThat(store.pinnedBytes()).isEqualTo(0L)

        fx.pin(1_500L, 2_500L)
        val onePinned = store.pinnedBytes()
        assertThat(onePinned).isGreaterThan(0L)
        assertThat(onePinned).isLessThan(store.usage(listOf("cell_samples")).bytes)

        db.execSQL(
            "INSERT INTO raw_frames (boot_id, raw_ref, ts_ms, codec, bytes) " +
                "VALUES ('boot-a', 1, 3000, 'qmi', X'0102030405')",
        )
        assertThat(store.pinnedBytes()).isGreaterThan(onePinned)
    }

    @Test
    fun `events that a saved or open incident references are kept`() = runTest {
        val saved = fx.incident(openedMs = 100_000L, state = IncidentState.CLOSED)
        val evidence = fx.event(1_000L)
        fx.evidence(fx.finding(saved, 1_000L), evidence)
        val pinnedEvent = fx.event(2_000L)
        fx.pinEvent(saved, pinnedEvent)
        val free = fx.event(3_000L)
        fx.incident(openedMs = 50_000L, state = IncidentState.OPEN)
        val afterOpen = fx.event(60_000L)
        val store = sizes()

        store.trimOldestUnpinned(listOf("events"), Long.MAX_VALUE)

        assertThat(ids("events")).containsExactly(evidence, pinnedEvent, afterOpen).inOrder()
        assertThat(fx.exists("events", free)).isFalse()
    }

    @Test
    fun `a sample whose cell an incident names is kept`() = runTest {
        val incident = fx.incident(openedMs = 100_000L)
        fx.incidentCell(incident, "lte:001-01:1:256")
        val named = sample(1_000L, cellKey = "lte:001-01:1:256")
        sample(2_000L, cellKey = "lte:001-01:1:257")

        sizes().trimOldestUnpinned(listOf("cell_samples"), Long.MAX_VALUE)

        assertThat(ids("cell_samples")).containsExactly(named)
    }

    @Test
    fun `rows inside a retention hold are kept`() = runTest {
        val held = sample(2_000L)
        sample(8_000L)
        val hold = holds.hold(1_000L, 3_000L)

        sizes().trimOldestUnpinned(listOf("cell_samples"), Long.MAX_VALUE)

        assertThat(ids("cell_samples")).containsExactly(held)
        hold.close()
    }

    @Test
    fun `nothing to free deletes nothing`() = runTest {
        sample(1_000L)
        val store = sizes()

        assertThat(store.trimOldestUnpinned(listOf("cell_samples"), 0L)).isEqualTo(0L)
        assertThat(store.trimOldestUnpinned(listOf("cell_samples"), -5L)).isEqualTo(0L)
        assertThat(store.trimOldestUnpinned(emptyList(), 100L)).isEqualTo(0L)
        assertThat(ids("cell_samples")).hasSize(1)
    }

    @Test
    fun `a large trim runs in batches and tells observers after each one`() = runTest {
        repeat(5) { sample(1_000L + it) }
        val store = sizes(batchRows = 2)
        val all = store.usage(listOf("cell_samples")).bytes

        val freed = store.trimOldestUnpinned(listOf("cell_samples"), Long.MAX_VALUE)

        assertThat(freed).isEqualTo(all)
        assertThat(ids("cell_samples")).isEmpty()
        assertThat(batches).isEqualTo(3)
        assertThat(store.usage(listOf("cell_samples"))).isEqualTo(TableUsage(0L, null))
    }

    @Test
    fun `the batch size is checked`() {
        assertFailsWith<IllegalArgumentException> { sizes(batchRows = 0) }
        assertFailsWith<IllegalArgumentException> { sizes(batchRows = RoomStoreSizes.MAX_BATCH_ROWS + 1) }
    }

    @Test
    fun `the total saturates instead of wrapping`() {
        val report = StoreSizeReport(
            mapOf("a" to TableUsage(Long.MAX_VALUE, null), "b" to TableUsage(10L, null)),
        )

        assertThat(report.totalBytes).isEqualTo(Long.MAX_VALUE)
    }
}
