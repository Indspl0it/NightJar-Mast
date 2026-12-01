package dev.nightjar.mast.store.db

import android.database.sqlite.SQLiteConstraintException
import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.store.api.PinReason
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class RoomPinRepositoryTest {
    private lateinit var db: NightJarDatabase
    private lateinit var repository: RoomPinRepository
    private var now = 5_000L

    @Before
    fun setUp() {
        db = NightJarDatabase.buildInMemory(RuntimeEnvironment.getApplication())
        repository = RoomPinRepository(db.pinDao()) { now }
        exec("INSERT INTO sims (id, iccid_hash, chip_color, first_seen_ms, last_seen_ms) VALUES (1, 'h1', 'sim_a', 0, 0)")
        exec("INSERT INTO sims (id, iccid_hash, chip_color, first_seen_ms, last_seen_ms) VALUES (2, 'h2', 'sim_b', 0, 0)")
        exec(
            "INSERT INTO incidents (id, kind, verdict, verdict_max, verdict_pre_gate, state, signature_hash, " +
                "opened_ms, last_ms, rule_version) VALUES ($INCIDENT, 'info', 0, 0, 0, 'open', 'sig', 1, 1, '1')",
        )
        listOf(EVENT_A, EVENT_B).forEachIndexed { seq, id ->
            exec(
                "INSERT INTO events (id, boot_id, source, seq, ts_elapsed_ns, ts_ms, confidence, backend, type, " +
                    "schema_version, payload) VALUES ($id, 'boot', 1, $seq, 0, 1000, 1, 'aosp', 1, 1, X'00')",
            )
        }
    }

    @After
    fun tearDown() = db.close()

    @Test
    fun aPinnedRangeCoversItsEndsAndNothingOutside() = runTest {
        repository.pinRange(1_000, 2_000)
        assertTrue(repository.isPinned(1_000))
        assertTrue(repository.isPinned(1_500))
        assertTrue(repository.isPinned(2_000))
        assertFalse(repository.isPinned(999))
        assertFalse(repository.isPinned(2_001))
    }

    @Test
    fun pinningTheSameRangeTwiceKeepsOneRow() = runTest {
        val first = repository.pinRange(1_000, 2_000, simId = 1)
        val second = repository.pinRange(1_000, 2_000, simId = 1)
        assertEquals(first, second)
        assertThat(repository.observePins().first()).hasSize(1)
    }

    @Test
    fun anotherSimOrReasonIsAnotherPin() = runTest {
        val user = repository.pinRange(1_000, 2_000, simId = 1)
        val otherSim = repository.pinRange(1_000, 2_000, simId = 2)
        val allSims = repository.pinRange(1_000, 2_000)
        val incident = repository.pinIncidentWindow(INCIDENT, 1_000, 2_000, simId = 1)
        assertThat(setOf(user, otherSim, allSims, incident)).hasSize(4)
        assertEquals(incident, repository.pinIncidentWindow(INCIDENT, 1_000, 2_000, simId = 1))
        val pins = repository.observePins().first()
        assertThat(pins.map { it.reason }).containsExactly(
            PinReason.USER, PinReason.USER, PinReason.USER, PinReason.INCIDENT_WINDOW,
        )
        assertThat(pins.single { it.id == incident }.incidentId).isEqualTo(INCIDENT)
    }

    @Test
    fun aOneInstantPinIsAllowedAndIdempotent() = runTest {
        val id = repository.pinRange(3_000, 3_000)
        assertEquals(id, repository.pinRange(3_000, 3_000))
        assertTrue(repository.isPinned(3_000))
        assertFalse(repository.isPinned(3_001))
    }

    @Test
    fun aRangeThatEndsBeforeItStartsIsRefused() = runTest {
        assertFailsWith<IllegalArgumentException> { repository.pinRange(2_000, 1_000) }
        assertFailsWith<IllegalArgumentException> { repository.pinIncidentWindow(INCIDENT, 2_000, 1_000) }
        assertThat(repository.observePins().first()).isEmpty()
    }

    @Test
    fun theWidestRangeWorks() = runTest {
        repository.pinRange(0, Long.MAX_VALUE)
        assertTrue(repository.isPinned(Long.MAX_VALUE - 1))
        assertTrue(repository.isPinned(0))
    }

    @Test
    fun anUnknownIncidentWritesNothing() = runTest {
        assertFailsWith<SQLiteConstraintException> { repository.pinIncidentWindow(999, 1_000, 2_000) }
        assertThat(repository.observePins().first()).isEmpty()
    }

    @Test
    fun unpinRemovesOnceAndRefusesUnknownIds() = runTest {
        val id = repository.pinRange(1_000, 2_000)
        assertTrue(repository.unpin(id))
        assertFalse(repository.unpin(id))
        assertFalse(repository.unpin(424_242))
        assertFalse(repository.isPinned(1_500))
    }

    @Test
    fun simPinsCoverOnlyTheirSimAndDeviceRowsNeedAnAllSimPin() = runTest {
        repository.pinRange(1_000, 2_000, simId = 1)
        assertTrue(repository.isPinned(1_500, simId = 1))
        assertFalse(repository.isPinned(1_500, simId = 2))
        assertFalse(repository.isPinned(1_500, simId = null))

        repository.pinRange(1_000, 2_000)
        assertTrue(repository.isPinned(1_500, simId = 2))
        assertTrue(repository.isPinned(1_500, simId = null))
    }

    @Test
    fun pinEventsIgnoresEmptyInputAndDuplicates() = runTest {
        repository.pinEvents(INCIDENT, emptyList())
        assertThat(db.pinDao().pinnedEventIds(INCIDENT)).isEmpty()

        repository.pinEvents(INCIDENT, listOf(EVENT_A, EVENT_A, EVENT_B))
        repository.pinEvents(INCIDENT, listOf(EVENT_B))
        assertThat(db.pinDao().pinnedEventIds(INCIDENT)).containsExactly(EVENT_A, EVENT_B).inOrder()
    }

    @Test
    fun pinEventsWithAnUnknownEventWritesNoPair() = runTest {
        assertFailsWith<SQLiteConstraintException> { repository.pinEvents(INCIDENT, listOf(EVENT_A, 999)) }
        assertThat(db.pinDao().pinnedEventIds(INCIDENT)).isEmpty()
        assertFailsWith<SQLiteConstraintException> { repository.pinEvents(999, listOf(EVENT_A)) }
    }

    @Test
    fun deletingTheIncidentDeletesItsPins() = runTest {
        repository.pinIncidentWindow(INCIDENT, 1_000, 2_000)
        repository.pinEvents(INCIDENT, listOf(EVENT_A))
        exec("DELETE FROM incidents WHERE id = $INCIDENT")
        assertThat(repository.observePins().first()).isEmpty()
        assertFalse(db.pinDao().isEventPinned(EVENT_A))
    }

    @Test
    fun theCreationTimeComesFromTheClockAndIsNeverNegative() = runTest {
        val first = repository.pinRange(1_000, 2_000)
        now = -1
        val second = repository.pinRange(3_000, 4_000)
        val created = repository.observePins().first().associate { it.id to it.createdMs }
        assertEquals(5_000L, created[first])
        assertEquals(0L, created[second])
    }

    @Test
    fun theModuleProvidesTheRoomRepository() {
        assertThat(StoreDatabaseModule.pinRepository(db)).isInstanceOf(RoomPinRepository::class.java)
    }

    private fun exec(sql: String) = db.openHelper.writableDatabase.execSQL(sql)

    private companion object {
        const val INCIDENT = 7L
        const val EVENT_A = 11L
        const val EVENT_B = 12L
    }
}
