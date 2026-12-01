package dev.nightjar.mast.app.wiring.policy4

import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import dev.nightjar.mast.store.api.WifiFamiliarDao
import dev.nightjar.mast.store.api.WifiFamiliarRow
import dev.nightjar.mast.ui.protect.rules.wifi.WifiCounts
import dev.nightjar.mast.ui.protect.rules.wifi.WifiCountsFeed
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import javax.inject.Provider
import javax.inject.Singleton

/**
 * Gives the Wi-Fi rules screen the number of familiar and new networks from the familiar Wi-Fi table.
 * The table holds keyed hashes only, so the screen gets counts and never a network name. The table is
 * read when the screen first collects, and again at each change of the table.
 */
@Module
@InstallIn(SingletonComponent::class)
object WifiCountsWiringModule {
    @Provides
    @Singleton
    fun wifiCountsFeed(dao: Provider<WifiFamiliarDao>): WifiCountsFeed = WifiCountsFeed {
        dao.get().observeAll().map(::wifiCountsOf).distinctUntilChanged()
    }
}

/** The familiar and new counts of [rows]. */
internal fun wifiCountsOf(rows: List<WifiFamiliarRow>): WifiCounts {
    val familiar = rows.count { it.familiar }
    return WifiCounts(familiar = familiar, seenNew = rows.size - familiar)
}
