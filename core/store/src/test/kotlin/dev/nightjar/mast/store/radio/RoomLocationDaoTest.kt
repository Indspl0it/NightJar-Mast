package dev.nightjar.mast.store.radio

import app.cash.turbine.test
import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.store.api.LocationFixRow
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class RoomLocationDaoTest {
    private lateinit var db: RadioTestDatabase
    private lateinit var location: RoomLocationDao

    @Before
    fun setUp() = runTest {
        db = RadioTestDatabase.create()
        location = db.locationDao()
        db.insertSims(SIM_A, SIM_B)
    }

    @After
    fun tearDown() = db.close()

    @Test
    fun fixesInRangeAndLatestFix() = runTest {
        val full = fix(ts = 200).copy(accM = 5.0, speedMps = 1.5, provider = "gps", moving = true)
        location.insertFixes(listOf(fix(ts = 100), full, fix(ts = 50)))

        assertThat(location.fixes(fromMs = 50, toMs = 200).map { it.tsMs }).containsExactly(50L, 100L).inOrder()
        assertThat(location.latestFix()?.copy(id = 0)).isEqualTo(full)
    }

    @Test
    fun observeLatestFixEmitsNullThenEachNewerFix() = runTest {
        location.observeLatestFix().test {
            assertThat(awaitItem()).isNull()
            location.insertFixes(listOf(fix(ts = 100)))
            assertThat(awaitItem()?.tsMs).isEqualTo(100)
            location.insertFixes(listOf(fix(ts = 300)))
            assertThat(awaitItem()?.tsMs).isEqualTo(300)
            cancelAndIgnoreRemainingEvents()
        }
    }

    /** Synthetic position: the point 0, 0 in the ocean, never a real place. */
    private fun fix(ts: Long) = LocationFixRow(tsMs = ts, lat = 0.0, lon = 0.0, provider = "passive", moving = false)
}
