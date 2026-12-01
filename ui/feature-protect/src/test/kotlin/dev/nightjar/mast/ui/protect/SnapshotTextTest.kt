package dev.nightjar.mast.ui.protect

import android.content.Context
import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.ui.protect.home.ui.backupPartitionsLine
import dev.nightjar.mast.ui.protect.home.ui.snapshotLine
import dev.nightjar.mast.ui.protect.home.vm.StockSnapshotState
import dev.nightjar.mast.ui.protect.home.vm.StockSnapshotView
import dev.nightjar.mast.ui.protect.rules.modem.BackupPartition
import dev.nightjar.mast.ui.protect.rules.modem.ModemBackup
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "en-rGB")
class SnapshotTextTest {
    private val context: Context = RuntimeEnvironment.getApplication()

    @Test
    fun `each snapshot state has its line`() {
        assertThat(snapshotLine(context, StockSnapshotView(StockSnapshotState.NONE))).isEqualTo("Not saved yet (saved before the first change)")
        assertThat(snapshotLine(context, StockSnapshotView(StockSnapshotState.SAVED))).isEqualTo("All settings saved")
        assertThat(snapshotLine(context, StockSnapshotView(StockSnapshotState.PARTIAL, unreadCount = 1))).isEqualTo("1 setting not read (cannot restore)")
        assertThat(snapshotLine(context, StockSnapshotView(StockSnapshotState.PARTIAL, unreadCount = 3))).isEqualTo("3 settings not read (cannot restore)")
        assertThat(snapshotLine(context, StockSnapshotView(StockSnapshotState.DAMAGED))).isEqualTo("Damaged (cannot restore old settings)")
        assertThat(snapshotLine(context, StockSnapshotView(StockSnapshotState.NEWER))).isEqualTo("From a newer NightJar (read only)")
    }

    @Test
    fun `unsaved changes and an earlier install follow the state`() {
        val view = StockSnapshotView(StockSnapshotState.SAVED, unsavedChanges = 2, earlierInstall = true)
        assertThat(snapshotLine(context, view))
            .isEqualTo("All settings saved · 2 changes without a saved old value · earlier install left changes")
        assertThat(snapshotLine(context, StockSnapshotView(StockSnapshotState.SAVED, unsavedChanges = 1)))
            .isEqualTo("All settings saved · 1 change without a saved old value")
    }

    @Test
    fun `the backup line lists the partitions by name and nothing without a backup`() {
        val present = ModemBackup.Present(
            listOf(
                BackupPartition("modemst2", 1L, "b", 2L),
                BackupPartition("fsg", 1L, "c", 3L),
                BackupPartition("modemst1", 1L, "a", 1L),
            ),
        )
        assertThat(backupPartitionsLine(present)).isEqualTo("fsg, modemst1, modemst2")
        assertThat(backupPartitionsLine(ModemBackup.None)).isNull()
        assertThat(backupPartitionsLine(ModemBackup.Unknown)).isNull()
        assertThat(backupPartitionsLine(ModemBackup.NotAvailable)).isNull()
    }
}
