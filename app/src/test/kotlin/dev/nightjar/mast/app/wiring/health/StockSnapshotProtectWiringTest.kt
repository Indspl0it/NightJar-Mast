package dev.nightjar.mast.app.wiring.health

import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.ui.health.vm.StockSnapshotSource
import dev.nightjar.mast.ui.health.vm.StockSnapshotStatus
import dev.nightjar.mast.ui.health.vm.StockSnapshotUi
import dev.nightjar.mast.ui.protect.home.vm.StockSnapshotState
import dev.nightjar.mast.ui.protect.home.vm.StockSnapshotView
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.runTest
import org.junit.Test

class StockSnapshotProtectWiringTest {
    @Test
    fun `every snapshot status maps to the same Protect state`() {
        val pairs = mapOf(
            StockSnapshotStatus.NONE to StockSnapshotState.NONE,
            StockSnapshotStatus.SAVED to StockSnapshotState.SAVED,
            StockSnapshotStatus.PARTIAL to StockSnapshotState.PARTIAL,
            StockSnapshotStatus.DAMAGED to StockSnapshotState.DAMAGED,
            StockSnapshotStatus.NEWER to StockSnapshotState.NEWER,
        )
        assertThat(pairs.keys).containsExactlyElementsIn(StockSnapshotStatus.entries)
        pairs.forEach { (status, state) -> assertThat(snapshotViewOf(StockSnapshotUi(status)).state).isEqualTo(state) }
    }

    @Test
    fun `the counts and the earlier install carry over`() {
        val ui = StockSnapshotUi(StockSnapshotStatus.PARTIAL, unreadCount = 3, earlierInstall = true, unsavedChanges = 2)
        assertThat(snapshotViewOf(ui))
            .isEqualTo(StockSnapshotView(StockSnapshotState.PARTIAL, unreadCount = 3, earlierInstall = true, unsavedChanges = 2))
    }

    @Test
    fun `the feed passes null while the bridge has not answered`() = runTest {
        val source = StockSnapshotSource { flowOf(null, StockSnapshotUi(StockSnapshotStatus.SAVED)) }
        val feed = StockSnapshotProtectWiringModule.stockSnapshotFeed(source)
        assertThat(feed.snapshots().toList()).containsExactly(null, StockSnapshotView(StockSnapshotState.SAVED)).inOrder()
    }
}
