package dev.nightjar.mast.app.wiring.health

import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.enforcement.snapshot.SnapshotOrigin
import dev.nightjar.mast.enforcement.snapshot.SnapshotReport
import dev.nightjar.mast.enforcement.snapshot.SnapshotState
import dev.nightjar.mast.ui.health.vm.StockSnapshotStatus
import dev.nightjar.mast.ui.health.vm.StockSnapshotUi
import org.junit.Test

class StockSnapshotHealthWiringTest {
    private fun report(
        state: SnapshotState,
        origin: SnapshotOrigin = SnapshotOrigin.FRESH,
        unknown: Set<String> = emptySet(),
    ) = SnapshotReport(state, origin, generation = 1, unknownKeys = unknown, simKeyPrefixes = emptyList(), openJournalEntries = 0)

    @Test
    fun `each bridge state maps to one Health status`() {
        assertThat(snapshotUiOf(report(SnapshotState.NONE)).status).isEqualTo(StockSnapshotStatus.NONE)
        assertThat(snapshotUiOf(report(SnapshotState.SEALED)).status).isEqualTo(StockSnapshotStatus.SAVED)
        assertThat(snapshotUiOf(report(SnapshotState.DAMAGED)).status).isEqualTo(StockSnapshotStatus.DAMAGED)
        assertThat(snapshotUiOf(report(SnapshotState.NEWER_SCHEMA)).status).isEqualTo(StockSnapshotStatus.NEWER)
    }

    @Test
    fun `a partial snapshot counts the unread settings and others count none`() {
        assertThat(snapshotUiOf(report(SnapshotState.SEALED_PARTIAL, unknown = setOf("a", "b"))))
            .isEqualTo(StockSnapshotUi(StockSnapshotStatus.PARTIAL, unreadCount = 2))
        assertThat(snapshotUiOf(report(SnapshotState.SEALED, unknown = setOf("a"))).unreadCount).isEqualTo(0)
    }

    @Test
    fun `changes left by an earlier install show the notice and a fresh install does not`() {
        assertThat(snapshotUiOf(report(SnapshotState.SEALED, SnapshotOrigin.AFTER_EARLIER_INSTALL)).earlierInstall).isTrue()
        assertThat(snapshotUiOf(report(SnapshotState.SEALED, SnapshotOrigin.CARRIED_OVER)).earlierInstall).isFalse()
        assertThat(snapshotUiOf(report(SnapshotState.SEALED, SnapshotOrigin.FRESH)).earlierInstall).isFalse()
        assertThat(snapshotUiOf(report(SnapshotState.SEALED, SnapshotOrigin.UPGRADED)).earlierInstall).isFalse()
    }
}
