package dev.nightjar.mast.store.travel

import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.core.api.store.ArrivalRecord
import dev.nightjar.mast.dal.api.plugin.SimSlot
import dev.nightjar.mast.store.db.NightJarDatabase
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class RoomArrivalStoreTest {
    private lateinit var db: NightJarDatabase
    private lateinit var store: RoomArrivalStore

    @Before
    fun setUp() {
        db = NightJarDatabase.buildInMemory(RuntimeEnvironment.getApplication())
        store = RoomArrivalStore(db)
    }

    @After
    fun tearDown() = db.close()

    private fun record(at: Long, sim: SimSlot = SimSlot(0), place: String? = "Singapore") =
        ArrivalRecord(at, sim, "525", place, "new_country", 240)

    @Test
    fun arrivalsComeBackOldestFirstInAHalfOpenRange() = runTest {
        store.add(record(300))
        store.add(record(100))
        store.add(record(200))
        assertThat(store.between(100, 300).map { it.atMs }).containsExactly(100L, 200L).inOrder()
        assertThat(store.between(0, 1_000).map { it.atMs }).containsExactly(100L, 200L, 300L).inOrder()
        assertThat(store.between(301, 1_000)).isEmpty()
    }

    @Test
    fun aMissingPlaceAndTheDeviceSlotSurvive() = runTest {
        store.add(record(50, sim = SimSlot.DEVICE, place = null))
        store.add(record(60, place = "  "))
        val rows = store.between(0, 100)
        assertThat(rows[0].sim.isDevice).isTrue()
        assertThat(rows[0].placeName).isNull()
        assertThat(rows[1].placeName).isNull()
    }
}
