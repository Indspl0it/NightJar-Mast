package dev.nightjar.mast.app.wiring.enforcement

import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.backend.bridgeclient.command.RestoreAllResult
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.runTest
import org.junit.Test

class OutOfAppRestoreReportsTest {
    @Test
    fun `each restore report goes on as counts and a failed read is skipped`() = runTest {
        val shown = mutableListOf<Pair<Int, Int>>()
        val reports = flowOf(
            RestoreAllResult.Done(restored = 2, failed = 1),
            RestoreAllResult.NotDone("timeout"),
            RestoreAllResult.Done(restored = 4, failed = 0),
        )

        OutOfAppRestoreReports(reports) { restored, failed -> shown += restored to failed }.run()

        assertThat(shown).containsExactly(2 to 1, 4 to 0).inOrder()
    }
}
