package dev.nightjar.mast.policy.autoblock

import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.core.api.model.CellKeys
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.test.runTest
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

// Synthetic test data only: test PLMN 001-01.

class FileAutoBlockLedgerTest {
    @get:Rule
    val folder = TemporaryFolder()

    private val cellA = CellKeys.global("lte", "001", "01", 7L, 100L)
    private val cellB = CellKeys.global("gsm", "001", "01", 3L, 55L)

    private fun ledger(name: String = "auto-block.json") = FileAutoBlockLedger(File(folder.root, name), Dispatchers.Unconfined)

    @Test
    fun `a missing file reads as empty`() = runTest {
        assertThat(ledger().load()).isEqualTo(AutoBlockLedgerState())
    }

    @Test
    fun `a saved state reads back the same`() = runTest {
        val state = AutoBlockLedgerState(
            watches = listOf(BlockWatch(0, cellA, BlockPhase.HELD, applied = true), BlockWatch(1, cellB)),
            suppressions = listOf(
                BlockSuppression(cellA, "tower:001-01:7", 10L, SuppressionReason.NO_SERVICE_LIFT),
                BlockSuppression(cellB, null, 20L, SuppressionReason.RESTORE_EVERYTHING),
            ),
        )

        assertThat(ledger().save(state)).isTrue()

        val read = ledger().load()
        assertThat(read.watches).containsExactlyElementsIn(state.watches)
        assertThat(read.suppressions).containsExactlyElementsIn(state.suppressions)
    }

    @Test
    fun `a save replaces the file and leaves no temporary file`() = runTest {
        val ledger = ledger()
        ledger.save(AutoBlockLedgerState(watches = listOf(BlockWatch(0, cellA))))
        ledger.save(AutoBlockLedgerState(watches = listOf(BlockWatch(1, cellB))))

        assertThat(ledger.load().watches.map { it.sim }).containsExactly(1)
        assertThat(folder.root.list()?.toList()).containsExactly("auto-block.json")
    }

    @Test
    fun `a file that is not valid reads as empty`() = runTest {
        File(folder.root, "auto-block.json").writeText("{ not json")

        assertThat(ledger().load()).isEqualTo(AutoBlockLedgerState())
    }

    @Test
    fun `a file that is too large reads as empty`() = runTest {
        File(folder.root, "auto-block.json").writeText(" ".repeat((FileAutoBlockLedger.MAX_FILE_BYTES + 1).toInt()))

        assertThat(ledger().load()).isEqualTo(AutoBlockLedgerState())
    }

    @Test
    fun `a folder that does not exist yet is made`() = runTest {
        val nested = FileAutoBlockLedger(File(folder.root, "deep/er/auto-block.json"), Dispatchers.Unconfined)

        assertThat(nested.save(AutoBlockLedgerState(watches = listOf(BlockWatch(0, cellA))))).isTrue()
        assertThat(nested.load().watches).hasSize(1)
    }

    @Test
    fun `a save that cannot write returns false`() = runTest {
        // A file where the folder should be.
        val blocker = folder.newFile("blocker")
        val broken = FileAutoBlockLedger(File(blocker, "auto-block.json"), Dispatchers.Unconfined)

        assertThat(broken.save(AutoBlockLedgerState())).isFalse()
    }

    @Test
    fun `records that are not valid are skipped and duplicates are dropped`() {
        val state = AutoBlockLedgerState(
            watches = listOf(
                BlockWatch(-1, cellA),
                BlockWatch(0, "not a cell"),
                BlockWatch(0, cellA),
                BlockWatch(0, cellB),
            ),
            suppressions = listOf(
                BlockSuppression("not a cell", null, 1L, SuppressionReason.NO_SERVICE_LIFT),
                BlockSuppression(cellA, null, -5L, SuppressionReason.NO_SERVICE_LIFT),
                BlockSuppression(cellA, "tower:001-01:7", 3L, SuppressionReason.NO_SERVICE_LIFT),
                BlockSuppression(cellA, "tower:001-01:7", 4L, SuppressionReason.RESTORE_EVERYTHING),
            ),
        )

        val clean = FileAutoBlockLedger.clean(state)

        assertThat(clean.watches).containsExactly(BlockWatch(0, cellA))
        assertThat(clean.suppressions).hasSize(1)
    }

    @Test
    fun `the oldest suppressions go first when the cap is reached`() {
        val many = (0 until FileAutoBlockLedger.MAX_SUPPRESSIONS + 5).map {
            BlockSuppression(cellA, "tower:001-01:$it", it.toLong(), SuppressionReason.NO_SERVICE_LIFT)
        }

        val clean = FileAutoBlockLedger.clean(AutoBlockLedgerState(suppressions = many))

        assertThat(clean.suppressions).hasSize(FileAutoBlockLedger.MAX_SUPPRESSIONS)
        assertThat(clean.suppressions.minOf { it.atMs }).isEqualTo(5L)
    }

    @Test
    fun `a file with unknown fields still reads`() = runTest {
        File(folder.root, "auto-block.json").writeText(
            """{"future":1,"watches":[{"sim":0,"cell":"$cellA","phase":"held","applied":true,"extra":2}]}""",
        )

        assertThat(ledger().load().watches).containsExactly(BlockWatch(0, cellA, BlockPhase.HELD, applied = true))
    }
}
