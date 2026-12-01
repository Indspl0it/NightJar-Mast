package dev.nightjar.mast.app.wiring.policy4

import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.store.api.WifiFamiliarRow
import dev.nightjar.mast.store.api.fake.FakeWifiFamiliarDao
import dev.nightjar.mast.ui.protect.rules.wifi.WifiCounts
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import org.junit.Test

class WifiCountsWiringTest {
    private fun row(hash: String, days: Int) = WifiFamiliarRow(bssidHash = hash, ssidHash = "s", daysSeen = days, firstDay = 1, lastDay = 1L + days)

    @Test
    fun `familiar networks are used on 3 or more days and the rest are new`() {
        assertThat(wifiCountsOf(emptyList())).isEqualTo(WifiCounts(0, 0))
        assertThat(wifiCountsOf(listOf(row("a", 1), row("b", 2), row("c", 3), row("d", 9)))).isEqualTo(WifiCounts(familiar = 2, seenNew = 2))
    }

    @Test
    fun `the feed counts the rows of the table`() = runTest {
        val dao = FakeWifiFamiliarDao()
        dao.upsert(row("a", 1))
        dao.upsert(row("b", 4))
        val feed = WifiCountsWiringModule.wifiCountsFeed { dao }
        assertThat(feed.counts().first()).isEqualTo(WifiCounts(familiar = 1, seenNew = 1))
    }
}
