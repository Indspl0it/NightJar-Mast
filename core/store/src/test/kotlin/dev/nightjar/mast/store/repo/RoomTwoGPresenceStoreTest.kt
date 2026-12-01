package dev.nightjar.mast.store.repo

import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.core.api.model.entity.TwoGPresenceRecord
import dev.nightjar.mast.store.api.TwoGPresenceRow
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
class RoomTwoGPresenceStoreTest {
    private lateinit var db: NightJarDatabase
    private lateinit var store: RoomTwoGPresenceStore

    @Before
    fun setUp() {
        db = NightJarDatabase.buildInMemory(RuntimeEnvironment.getApplication())
        store = RoomTwoGPresenceStore(db)
    }

    @After
    fun tearDown() = db.close()

    @Test
    fun `markDay creates a record and get reads it back`() = runTest {
        val record = store.markDay("001-01", "place-1", 100L, sibGeranSeen = false)

        assertThat(record).isEqualTo(
            TwoGPresenceRecord("001-01", "place-1", daysSeen = 1, firstDay = 100L, lastDay = 100L),
        )
        assertThat(store.get("001-01", "place-1")).isEqualTo(record)
        assertThat(store.get("001-01", "place-2")).isNull()
        assertThat(store.get("001-02", "place-1")).isNull()
    }

    @Test
    fun `a day counts once, also when it is recorded many times`() = runTest {
        repeat(5) { store.markDay("001-01", "place-1", 100L, sibGeranSeen = false) }
        store.markDay("001-01", "place-1", 101L, sibGeranSeen = false)

        val record = store.markDay("001-01", "place-1", 90L, sibGeranSeen = false)

        assertThat(record.daysSeen).isEqualTo(3)
        assertThat(record.firstDay).isEqualTo(90L)
        assertThat(record.lastDay).isEqualTo(101L)
    }

    @Test
    fun `a late day inside the range is not counted, so 2G becomes normal only later`() = runTest {
        store.markDay("001-01", "place-1", 100L, sibGeranSeen = false)
        store.markDay("001-01", "place-1", 110L, sibGeranSeen = false)

        assertThat(store.markDay("001-01", "place-1", 105L, sibGeranSeen = false).daysSeen).isEqualTo(2)
    }

    @Test
    fun `the 2G neighbour flag is kept once set`() = runTest {
        store.markDay("001-01", "place-1", 100L, sibGeranSeen = true)

        val record = store.markDay("001-01", "place-1", 101L, sibGeranSeen = false)

        assertThat(record.sibGeranSeen).isTrue()
        assertThat(store.get("001-01", "place-1")?.sibGeranSeen).isTrue()
    }

    @Test
    fun `markIncident sets the time on an existing record and does nothing without one`() = runTest {
        store.markDay("001-01", "place-1", 100L, sibGeranSeen = false)

        store.markIncident("001-01", "place-1", 9_000L)
        store.markIncident("001-01", "place-2", 9_000L)

        assertThat(store.get("001-01", "place-1")?.lastIncidentMs).isEqualTo(9_000L)
        assertThat(store.get("001-01", "place-2")).isNull()
        val after = store.markDay("001-01", "place-1", 101L, sibGeranSeen = false)
        assertThat(after.lastIncidentMs).isEqualTo(9_000L)
        assertThat(after.daysSeen).isEqualTo(2)
    }

    @Test
    fun `forPlace gives every network at the place in network order`() = runTest {
        val b = store.markDay("001-02", "place-1", 100L, sibGeranSeen = false)
        val a = store.markDay("001-01", "place-1", 100L, sibGeranSeen = true)
        store.markDay("001-01", "place-2", 100L, sibGeranSeen = false)

        assertThat(store.forPlace("place-1")).containsExactly(a, b).inOrder()
        assertThat(store.forPlace("place-9")).isEmpty()
    }

    @Test
    fun `markDay refuses bad input and stores nothing`() = runTest {
        assertFailsWith<IllegalArgumentException> { store.markDay("001-01", "place-1", -1L, sibGeranSeen = false) }
        assertFailsWith<IllegalArgumentException> { store.markDay("", "place-1", 100L, sibGeranSeen = false) }
        assertFailsWith<IllegalArgumentException> { store.markDay("001-01", "", 100L, sibGeranSeen = false) }

        assertThat(store.get("001-01", "place-1")).isNull()
        assertThat(store.forPlace("place-1")).isEmpty()
    }

    @Test
    fun `a corrupt row reads as no record and the next day starts it again with its flags`() = runTest {
        db.twoGPresenceDao().upsert(
            TwoGPresenceRow(
                plmn = "001-01",
                placeKey = "place-1",
                daysSeen = 4,
                firstDay = 200L,
                lastDay = 100L,
                sibGeranSeen = true,
                lastIncidentMs = 5L,
            ),
        )

        assertThat(store.get("001-01", "place-1")).isNull()
        assertThat(store.forPlace("place-1")).isEmpty()

        val record = store.markDay("001-01", "place-1", 150L, sibGeranSeen = false)

        assertThat(record).isEqualTo(
            TwoGPresenceRecord(
                plmn = "001-01",
                placeKey = "place-1",
                daysSeen = 1,
                firstDay = 150L,
                lastDay = 150L,
                sibGeranSeen = true,
                lastIncidentMs = 5L,
            ),
        )
    }
}
