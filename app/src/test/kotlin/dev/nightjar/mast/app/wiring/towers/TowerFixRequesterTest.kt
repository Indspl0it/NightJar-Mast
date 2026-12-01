package dev.nightjar.mast.app.wiring.towers

import com.google.common.truth.Truth.assertThat
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.runTest
import org.junit.Test

class TowerFixRequesterTest {

    private var now = 10_000_000L
    private var newest: Long? = null
    private var asked = 0

    private fun requester(request: suspend () -> Unit = { asked++ }) = TowerFixRequester(
        bus = { error("The bus is not used here.") },
        cells = { error("The cells are not used here.") },
        lastFixMs = { newest },
        nowMs = { now },
        request = request,
    )

    @Test
    fun onlyAChangeToACellWithoutAPositionCounts() = runTest {
        val placed = setOf("placed")
        val keys = flowOf(
            0 to "new-a",
            0 to "new-a",
            0 to "placed",
            1 to "new-b",
            0 to "new-a",
            1 to "new-b",
        )

        val out = unplacedCellChanges(keys) { it in placed }.toList()

        // new-a on SIM 1, new-b on SIM 2, and new-a again after SIM 1 moved to the placed cell.
        assertThat(out).hasSize(3)
    }

    @Test
    fun noFixAtAllAsksForOne() = runTest {
        newest = null

        requester().onUnplacedCell()

        assertThat(asked).isEqualTo(1)
    }

    @Test
    fun aFreshPassiveFixIsEnoughAndNoRequestStarts() = runTest {
        newest = now - TowerFixRequester.STALE_MS + 1

        requester().onUnplacedCell()

        assertThat(asked).isEqualTo(0)
    }

    @Test
    fun anOldFixAsksForOne() = runTest {
        newest = now - TowerFixRequester.STALE_MS - 1

        requester().onUnplacedCell()

        assertThat(asked).isEqualTo(1)
    }

    @Test
    fun aFailedRequestIsReportedAndNotRepeated() = runTest {
        val subject = requester { throw IllegalStateException("no receiver") }

        subject.onUnplacedCell()

        assertThat(asked).isEqualTo(0)
    }
}
