package dev.nightjar.mast.store.repo

import androidx.room.withTransaction
import dev.nightjar.mast.core.api.event.EventType
import dev.nightjar.mast.core.api.model.entity.RawEventRef
import dev.nightjar.mast.core.api.store.EventQuery
import dev.nightjar.mast.dal.api.plugin.SimSlot
import dev.nightjar.mast.store.api.BatchingWriter
import dev.nightjar.mast.store.api.Blob
import dev.nightjar.mast.store.api.DroppedInterval
import dev.nightjar.mast.store.api.FindingEvidenceRow
import dev.nightjar.mast.store.api.FindingRow
import dev.nightjar.mast.store.api.QueuedRow
import dev.nightjar.mast.store.api.RawCodec
import dev.nightjar.mast.store.api.RawFrameRow
import dev.nightjar.mast.store.db.NightJarDatabase
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.test.runTest
import nightjar.contract.v1.Confidence
import nightjar.contract.v1.NormalizedEvent
import nightjar.contract.v1.RegistrationState
import nightjar.contract.v1.Source
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** The contract of the core:api fake event store, run against the Room store. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class RoomEventStoreTest {
    /** Keeps offered event rows until [flush], then inserts them as the store writer does. */
    private class TestWriter(private val db: NightJarDatabase, var accept: Boolean = true) : BatchingWriter {
        val pending = ArrayList<QueuedRow.Event>()

        override fun offer(row: QueuedRow): Boolean {
            if (!accept || row !is QueuedRow.Event) return false
            pending += row
            return true
        }

        override suspend fun flush() {
            val rows = pending.map { it.row }
            pending.clear()
            db.withTransaction { db.eventDao().insertEvents(rows) }
        }

        override val queued: Int get() = pending.size

        override val drops: Flow<DroppedInterval> = emptyFlow()
    }

    private lateinit var db: NightJarDatabase
    private lateinit var writer: TestWriter
    private lateinit var store: RoomEventStore

    @Before
    fun setUp() {
        db = NightJarDatabase.buildInMemory(RuntimeEnvironment.getApplication())
        writer = TestWriter(db)
        store = RoomEventStore(db, writer, FixedRepoClock()) { "test-boot" }
    }

    @After
    fun tearDown() {
        db.close()
    }

    private fun event(seq: Long, wallMs: Long = 1_000L + seq, sim: Int = 0, body: Boolean = true) =
        NormalizedEvent(
            seq = seq,
            ts_elapsed_ns = seq * 1_000L,
            sim = sim,
            source = Source.SOURCE_F3,
            confidence = Confidence.CONFIDENCE_MEDIUM,
            backend = "qualcomm",
            ts_wall_ms = wallMs,
            raw_refs = listOf(seq, 300L),
            registration_state = if (body) REGISTERED else null,
        )

    private companion object {
        val REGISTERED = RegistrationState(state = RegistrationState.State.STATE_REGISTERED_HOME)
    }

    @Test
    fun appendedEventsComeBackEqualAfterTheWriterCommits() = runTest {
        db.addSim(slot = 0)
        val events = listOf(event(3L), event(1L), event(2L, sim = -1, body = false))

        store.appendBatch(events)
        writer.flush()

        assertEquals(listOf(event(1L), event(2L, sim = -1, body = false), event(3L)), store.bySeqRange(1L, 3L))
    }

    @Test
    fun aRepeatedAppendStoresNoDuplicate() = runTest {
        store.appendBatch(listOf(event(5L)))
        store.appendBatch(listOf(event(5L)))
        writer.flush()

        assertEquals(1, store.bySeqRange(0L, 10L).size)
    }

    @Test
    fun aRefusedRowIsWrittenDirectly() = runTest {
        writer.accept = false

        store.appendBatch(listOf(event(7L)))

        assertEquals(listOf(7L), store.bySeqRange(7L, 7L).map { it.seq })
    }

    @Test
    fun bySeqRangeIsInclusiveAndLimited() = runTest {
        store.appendBatch((1L..6L).map { event(it, sim = -1) })
        writer.flush()

        assertEquals(listOf(2L, 3L, 4L), store.bySeqRange(2L, 4L).map { it.seq })
        assertEquals(listOf(2L, 3L), store.bySeqRange(2L, 4L, limit = 2).map { it.seq })
        assertTrue(store.bySeqRange(4L, 2L).isEmpty())
        assertFailsWith<IllegalArgumentException> { store.bySeqRange(1L, 2L, limit = 0) }
    }

    @Test
    fun queryFiltersTimeSeqSimAndType() = runTest {
        db.addSim(slot = 0)
        store.appendBatch(
            listOf(
                event(1L, wallMs = 100L),
                event(2L, wallMs = 200L, sim = -1),
                event(3L, wallMs = 300L, body = false),
            ),
        )
        writer.flush()

        assertEquals(listOf(1L, 3L), store.query(EventQuery(0L, 1_000L, sims = setOf(SimSlot(0)))).map { it.seq })
        assertEquals(listOf(2L), store.query(EventQuery(150L, 250L)).map { it.seq })
        assertEquals(listOf(3L), store.query(EventQuery(0L, 1_000L, afterSeq = 2L)).map { it.seq })
        assertEquals(
            listOf(1L, 2L),
            store.query(EventQuery(0L, 1_000L, types = setOf(EventType.REGISTRATION_STATE))).map { it.seq },
        )
        assertEquals(listOf(1L), store.query(EventQuery(0L, 1_000L, limit = 1)).map { it.seq })
    }

    @Test
    fun theDeviceSlotMatchesEventsWithoutASimAndSimsWithoutASlot() = runTest {
        db.addSim(slot = 0)
        store.appendBatch(listOf(event(1L), event(2L, sim = -1), event(3L, sim = 1)))
        writer.flush()

        // Slot 1 has no SIM row, so its event is stored without a SIM and reads as device-wide.
        assertEquals(listOf(2L, 3L), store.query(EventQuery(0L, 10_000L, sims = setOf(SimSlot.DEVICE))).map { it.seq })
        assertEquals(listOf(1L, 2L, 3L), store.query(EventQuery(0L, 10_000L, sims = setOf(SimSlot(0), SimSlot.DEVICE))).map { it.seq })
    }

    @Test
    fun aRareTypeIsFoundAcrossManyPagesInSequenceOrder() = runTest {
        db.addSim(slot = 0)
        val rows = RoomEventStore.PAGE_ROWS.toInt() * 3
        // Most events have no body; every 700th has one. Two sources share sequence numbers.
        val many = (1L..rows).map { event(it, wallMs = 10L, body = it % 700L == 0L) }
        val other = (1L..rows step 350L).map { event(it, wallMs = 10L).copy(source = Source.SOURCE_QMI) }
        store.appendBatch(many + other)
        writer.flush()

        val found = store.query(EventQuery(0L, 1_000L, types = setOf(EventType.REGISTRATION_STATE), limit = 1_000))
        val expected = (many.filter { it.registration_state != null } + other).map { it.seq }.sorted()

        assertEquals(expected, found.map { it.seq })
        assertEquals(rows, store.bySeqRange(1L, rows.toLong(), limit = EventQuery.MAX_LIMIT).count { it.source == Source.SOURCE_F3 })
    }

    @Test
    fun everyEventTypeHasABodyFieldNumber() {
        val missing = EventType.entries.filter { EventTypeTags.tagsOf(setOf(it)).isEmpty() }

        assertTrue(missing.isEmpty(), "No body field number for $missing")
    }

    @Test
    fun maxSeqIsNullWhenEmpty() = runTest {
        assertNull(store.maxSeq())
        store.appendBatch(listOf(event(4L), event(9L)))
        writer.flush()
        assertEquals(9L, store.maxSeq())
    }

    @Test
    fun purgeRemovesOldEventsButKeepsEvidence() = runTest {
        store.appendBatch((1L..3L).map { event(it, wallMs = 10L * it, sim = -1) })
        writer.flush()
        val evidenceEventId = db.openHelper.readableDatabase.query("SELECT id FROM events WHERE seq = 1").use {
            it.moveToFirst()
            it.getLong(0)
        }
        val findingId = db.findingDao().insertFinding(
            FindingRow(
                analyzerId = "network_downgrade",
                analyzerVersion = 1,
                analyzerOrigin = "bundled",
                signalId = "forced_2g_redirect",
                severity = "high",
                strength = "strong",
                reasonKey = "reason_forced_2g",
                tsMs = 10L,
                gatesEvaluated = "[]",
            ),
        )
        db.findingDao().insertEvidence(listOf(FindingEvidenceRow(findingId, evidenceEventId, 0)))

        assertEquals(1, store.purgeBefore(25L))
        assertEquals(listOf(1L, 3L), store.bySeqRange(0L, 100L).map { it.seq })
    }

    @Test
    fun resolveRawGivesTheStoredFrameBytes() = runTest {
        db.rawDao().insertFrames(
            listOf(
                RawFrameRow(
                    bootId = "test-boot",
                    rawRef = 300L,
                    tsMs = 1L,
                    codec = RawCodec.QMI,
                    bytes = Blob.of(byteArrayOf(1, 2)),
                ),
                RawFrameRow(bootId = "test-boot", rawRef = 301L, tsMs = 1L, codec = RawCodec.QMI, available = false),
            ),
        )

        assertContentEquals(byteArrayOf(1, 2), store.resolveRaw(RawEventRef("test-boot", 300L)))
        assertNull(store.resolveRaw(RawEventRef("test-boot", 301L)))
        assertNull(store.resolveRaw(RawEventRef("other-boot", 300L)))
    }
}
