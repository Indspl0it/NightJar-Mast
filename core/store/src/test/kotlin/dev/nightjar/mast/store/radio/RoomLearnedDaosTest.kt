package dev.nightjar.mast.store.radio

import app.cash.turbine.test
import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.store.api.TwoGPresenceRow
import dev.nightjar.mast.store.api.WifiFamiliarRow
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class RoomLearnedDaosTest {
    private lateinit var db: RadioTestDatabase
    private lateinit var twoG: RoomTwoGPresenceDao
    private lateinit var wifi: RoomWifiFamiliarDao

    @Before
    fun setUp() {
        db = RadioTestDatabase.create()
        twoG = db.twoGPresenceDao()
        wifi = db.wifiFamiliarDao()
    }

    @After
    fun tearDown() = db.close()

    @Test
    fun twoGPresenceUpsertsByNetworkAndPlace() = runTest {
        twoG.upsert(TwoGPresenceRow(plmn = PLMN, placeKey = "place-b", daysSeen = 1, firstDay = 100, lastDay = 100))
        twoG.upsert(TwoGPresenceRow(plmn = PLMN, placeKey = "place-a"))
        val updated = TwoGPresenceRow(
            plmn = PLMN,
            placeKey = "place-b",
            daysSeen = 2,
            firstDay = 100,
            lastDay = 101,
            sibGeranSeen = true,
            lastIncidentMs = 5,
        )
        twoG.upsert(updated)
        twoG.upsert(TwoGPresenceRow(plmn = "001-02", placeKey = "place-a"))

        assertThat(twoG.get(PLMN, "place-b")).isEqualTo(updated)
        assertThat(twoG.get(PLMN, "place-c")).isNull()
        assertThat(twoG.forPlmn(PLMN).map { it.placeKey }).containsExactly("place-a", "place-b").inOrder()
        val defaults = twoG.get(PLMN, "place-a")
        assertThat(defaults?.daysSeen).isEqualTo(0)
        assertThat(defaults?.sibGeranSeen).isFalse()
    }

    @Test
    fun wifiFamiliarUpsertsByBssidHashAndListsBySsidHash() = runTest {
        wifi.upsert(network("bssid-2", days = 1))
        wifi.upsert(network("bssid-1", days = 1))
        wifi.upsert(network("bssid-1", days = 2))
        wifi.upsert(network("bssid-3", days = 1).copy(ssidHash = "ssid-other"))

        assertThat(wifi.get("bssid-1")?.daysSeen).isEqualTo(2)
        assertThat(wifi.get("bssid-9")).isNull()
        assertThat(wifi.bySsid(SSID).map { it.bssidHash }).containsExactly("bssid-1", "bssid-2").inOrder()
    }

    @Test
    fun observeFamiliarListsNetworksUsedOnThreeOrMoreDays() = runTest {
        wifi.observeFamiliar().test {
            assertThat(awaitItem()).isEmpty()
            wifi.upsert(network("bssid-1", days = WifiFamiliarRow.FAMILIAR_DAYS - 1))
            // Below the threshold: the list stays empty, so distinctUntilChanged emits nothing.
            expectNoEvents()
            wifi.upsert(network("bssid-1", days = WifiFamiliarRow.FAMILIAR_DAYS))
            assertThat(awaitItem().map { it.bssidHash }).containsExactly("bssid-1")
            cancelAndIgnoreRemainingEvents()
        }
    }

    @Test
    fun observeAllListsEveryKeptNetwork() = runTest {
        wifi.observeAll().test {
            assertThat(awaitItem()).isEmpty()
            wifi.upsert(network("bssid-2", days = 1))
            assertThat(awaitItem().map { it.bssidHash }).containsExactly("bssid-2")
            wifi.upsert(network("bssid-1", days = WifiFamiliarRow.FAMILIAR_DAYS))
            assertThat(awaitItem().map { it.bssidHash }).containsExactly("bssid-1", "bssid-2").inOrder()
            cancelAndIgnoreRemainingEvents()
        }
    }

    private fun network(bssidHash: String, days: Int) =
        WifiFamiliarRow(bssidHash = bssidHash, ssidHash = SSID, daysSeen = days, firstDay = 100, lastDay = 100L + days)

    private companion object {
        /** The test network 001-01. */
        const val PLMN = "001-01"
        const val SSID = "ssid-hash-a"
    }
}
