package dev.nightjar.mast.correlation.group

import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.core.api.model.detection.Finding
import dev.nightjar.mast.core.api.model.detection.SignalClass
import dev.nightjar.mast.dal.api.plugin.SimSlot
import org.junit.Test

/** The same findings in the same order always give the same groups. */
class GroupingReplayTest {

    private val script: List<Finding> = listOf(
        finding(sim = SIM_0, cell = lteCell(256), signalKey = "null_cipher", atNs = 0, evidenceSeq = 1),
        finding(sim = SIM_1, cell = lteCell(256), signalKey = "null_cipher", atNs = minutes(0, 30), evidenceSeq = 2),
        finding(sim = SIM_0, cell = lteCell(512), signalKey = "redirect_2g", atNs = minutes(1), evidenceSeq = 3),
        finding(sim = SIM_0, cell = lteCell(300), signalKey = "redirect_2g", atNs = minutes(2), evidenceSeq = 4),
        finding(sim = SIM_0, cell = null, signalKey = "imsi_paging", atNs = minutes(3), evidenceSeq = 5),
        finding(
            sim = SimSlot.DEVICE,
            clusterKey = Finding.NO_CLUSTER,
            signalKey = "modem_restart",
            atNs = minutes(4),
            evidenceSeq = 6,
        ),
        finding(sim = SIM_0, cell = null, signalKey = "imsi_paging", atNs = minutes(5), evidenceSeq = 7),
        finding(sim = SIM_1, cell = lteCell(256), signalKey = "null_cipher", atNs = minutes(6), evidenceSeq = 8),
        finding(
            sim = SIM_0,
            cell = lteCell(256),
            signalKey = "new_tower",
            signalClass = SignalClass.WEAK,
            atNs = minutes(11),
            evidenceSeq = 9,
        ),
        finding(sim = SIM_0, cell = lteCell(512), signalKey = "redirect_2g", atNs = minutes(12), evidenceSeq = 10),
        finding(sim = SIM_0, cell = lteCell(256), signalKey = "null_cipher", atNs = minutes(30), evidenceSeq = 11),
    )

    private fun replay(): List<GroupingUpdate> {
        val g = grouper(TestClock(0))
        return script.map { g.accept(it) }
    }

    @Test
    fun `two replays give equal updates`() {
        assertThat(replay()).isEqualTo(replay())
    }

    @Test
    fun `the script gives the expected groups`() {
        val updates = replay()
        assertThat(updates.map { it.group.id }).containsExactly(1L, 2L, 3L, 1L, 4L, 5L, 4L, 2L, 1L, 6L, 7L).inOrder()
        // At 30 min every earlier group is idle for 15 min or more, so they all close, in ID order.
        assertThat(updates.last().closed.map { it.id }).containsExactly(1L, 2L, 3L, 4L, 5L, 6L).inOrder()
        assertThat(updates.dropLast(1).all { it.closed.isEmpty() }).isTrue()
    }

    @Test
    fun `the first group holds its findings in arrival order`() {
        val first = replay().last().closed.first { it.id == 1L }
        assertThat(first.findings.map { it.evidenceSeqs.single() }).containsExactly(1L, 4L, 9L).inOrder()
        assertThat(first.signalKeys).containsExactly("new_tower", "null_cipher", "redirect_2g").inOrder()
        assertThat(first.firstNs).isEqualTo(0)
        assertThat(first.lastNs).isEqualTo(minutes(11))
    }
}
