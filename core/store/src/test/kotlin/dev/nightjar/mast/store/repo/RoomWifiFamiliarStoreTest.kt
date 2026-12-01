package dev.nightjar.mast.store.repo

import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.core.api.model.entity.WifiFamiliarRecord
import dev.nightjar.mast.store.api.WifiFamiliarRow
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
class RoomWifiFamiliarStoreTest {
    private lateinit var db: NightJarDatabase
    private lateinit var store: RoomWifiFamiliarStore

    @Before
    fun setUp() {
        db = NightJarDatabase.buildInMemory(RuntimeEnvironment.getApplication())
        store = RoomWifiFamiliarStore(db)
    }

    @After
    fun tearDown() = db.close()

    private fun record(bssid: String, days: Int, first: Long, last: Long) =
        WifiFamiliarRecord(bssidHash = bssid, ssidHash = "ssid-1", daysSeen = days, firstDay = first, lastDay = last)

    @Test
    fun `markDay creates a record and get reads it back`() = runTest {
        val record = store.markDay("bssid-1", "ssid-1", 100L)

        assertThat(record).isEqualTo(record("bssid-1", days = 1, first = 100L, last = 100L))
        assertThat(store.get("bssid-1")).isEqualTo(record)
        assertThat(store.get("bssid-2")).isNull()
    }

    @Test
    fun `a day counts once and the network is familiar after three separate days`() = runTest {
        store.markDay("bssid-1", "ssid-1", 100L)
        store.markDay("bssid-1", "ssid-1", 100L)
        store.markDay("bssid-1", "ssid-1", 101L)
        val twice = store.markDay("bssid-1", "ssid-1", 101L)
        assertThat(twice.daysSeen).isEqualTo(2)
        assertThat(twice.familiar).isFalse()

        val third = store.markDay("bssid-1", "ssid-1", 105L)

        assertThat(third).isEqualTo(record("bssid-1", days = 3, first = 100L, last = 105L))
        assertThat(third.familiar).isTrue()
        assertThat(store.get("bssid-1")).isEqualTo(third)
    }

    @Test
    fun `a day before the first day counts and moves the first day`() = runTest {
        store.markDay("bssid-1", "ssid-1", 100L)

        val record = store.markDay("bssid-1", "ssid-1", 90L)

        assertThat(record.daysSeen).isEqualTo(2)
        assertThat(record.firstDay).isEqualTo(90L)
        assertThat(record.lastDay).isEqualTo(100L)
    }

    @Test
    fun `a late day inside the range is not counted, so familiar can only come later`() = runTest {
        store.markDay("bssid-1", "ssid-1", 100L)
        store.markDay("bssid-1", "ssid-1", 110L)

        val record = store.markDay("bssid-1", "ssid-1", 105L)

        assertThat(record.daysSeen).isEqualTo(2)
        assertThat(record.familiar).isFalse()
    }

    @Test
    fun `the newest SSID hash replaces the stored one`() = runTest {
        store.markDay("bssid-1", "ssid-old", 100L)

        val record = store.markDay("bssid-1", "ssid-new", 101L)

        assertThat(record.ssidHash).isEqualTo("ssid-new")
        assertThat(store.get("bssid-1")?.ssidHash).isEqualTo("ssid-new")
    }

    @Test
    fun `markDay refuses a day before the epoch and an empty BSSID hash and stores nothing`() = runTest {
        assertFailsWith<IllegalArgumentException> { store.markDay("bssid-1", "ssid-1", -1L) }
        assertFailsWith<IllegalArgumentException> { store.markDay("", "ssid-1", 100L) }

        assertThat(store.get("bssid-1")).isNull()
        assertThat(store.get("")).isNull()
    }

    @Test
    fun `purgeUnseenSince removes records last seen before the day and counts them`() = runTest {
        store.markDay("old", "ssid-1", 10L)
        store.markDay("edge", "ssid-1", 20L)
        store.markDay("new", "ssid-1", 30L)

        assertThat(store.purgeUnseenSince(20L)).isEqualTo(1)

        assertThat(store.get("old")).isNull()
        assertThat(store.get("edge")).isNotNull()
        assertThat(store.get("new")).isNotNull()
        assertThat(store.purgeUnseenSince(20L)).isEqualTo(0)
    }

    @Test
    fun `a corrupt row reads as no record and the next day starts it again`() = runTest {
        db.wifiFamiliarDao().upsert(
            WifiFamiliarRow(bssidHash = "bssid-1", ssidHash = "ssid-1", daysSeen = 5, firstDay = 200L, lastDay = 100L),
        )

        assertThat(store.get("bssid-1")).isNull()

        val record = store.markDay("bssid-1", "ssid-1", 150L)

        assertThat(record).isEqualTo(record("bssid-1", days = 1, first = 150L, last = 150L))
        assertThat(store.get("bssid-1")).isEqualTo(record)
    }
}
