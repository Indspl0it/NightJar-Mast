package dev.nightjar.mast.correlation.group

import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.core.api.model.detection.Finding
import dev.nightjar.mast.core.api.model.detection.SignalClass
import dev.nightjar.mast.dal.api.plugin.SimSlot
import org.junit.Test
import kotlin.concurrent.thread
import kotlin.test.assertFailsWith

class IncidentGrouperTest {

    // Join window edges.

    @Test
    fun `a signal 9 min 59 s after the latest signal joins the group`() {
        val g = grouper()
        val first = g.accept(finding(atNs = 0))
        val second = g.accept(finding(signalKey = "redirect_2g", atNs = minutes(9, 59)))
        assertThat(second.startedNewGroup).isFalse()
        assertThat(second.group.id).isEqualTo(first.group.id)
        assertThat(second.group.findings).hasSize(2)
    }

    @Test
    fun `a signal exactly 10 min after the latest signal joins the group`() {
        val g = grouper()
        val first = g.accept(finding(atNs = 0))
        assertThat(g.accept(finding(atNs = minutes(10))).group.id).isEqualTo(first.group.id)
    }

    @Test
    fun `a signal 10 min 1 s after the latest signal starts a new group`() {
        val g = grouper()
        val first = g.accept(finding(atNs = 0))
        val second = g.accept(finding(signalKey = "redirect_2g", atNs = minutes(10, 1)))
        assertThat(second.startedNewGroup).isTrue()
        assertThat(second.group.id).isNotEqualTo(first.group.id)
        // The first group is idle for only 10 min 1 s, so it is still open.
        assertThat(second.closed).isEmpty()
        assertThat(g.openGroups().map { it.id }).containsExactly(first.group.id, second.group.id).inOrder()
    }

    @Test
    fun `the window counts from the latest signal, not the first`() {
        val g = grouper()
        val first = g.accept(finding(atNs = 0))
        g.accept(finding(atNs = minutes(8)))
        assertThat(g.accept(finding(atNs = minutes(17, 59))).group.id).isEqualTo(first.group.id)
    }

    // Close time edges, with the injected clock.

    @Test
    fun `a group is still open 14 min 59 s after its latest signal`() {
        val clock = TestClock()
        val g = grouper(clock)
        g.accept(finding(atNs = 0))
        clock.nowNs = minutes(14, 59)
        assertThat(g.closeIdle()).isEmpty()
        assertThat(g.openGroups()).hasSize(1)
    }

    @Test
    fun `a group closes 15 min 1 s after its latest signal`() {
        val clock = TestClock()
        val g = grouper(clock)
        val first = g.accept(finding(atNs = 0))
        clock.nowNs = minutes(15, 1)
        val closed = g.closeIdle()
        assertThat(closed.map { it.id }).containsExactly(first.group.id)
        assertThat(closed.single().closeReason).isEqualTo(CloseReason.IDLE)
        assertThat(closed.single().open).isFalse()
        assertThat(g.openGroups()).isEmpty()
        assertThat(g.stats().closedIdle).isEqualTo(1)
    }

    @Test
    fun `the close time counts from the latest signal`() {
        val clock = TestClock()
        val g = grouper(clock)
        g.accept(finding(atNs = 0))
        g.accept(finding(atNs = minutes(9)))
        clock.nowNs = minutes(23, 59)
        assertThat(g.closeIdle()).isEmpty()
        clock.nowNs = minutes(24, 1)
        assertThat(g.closeIdle()).hasSize(1)
    }

    @Test
    fun `the time to the next close is known so no periodic check is needed`() {
        val clock = TestClock()
        val g = grouper(clock)
        assertThat(g.nextCloseInMs()).isNull()

        g.accept(finding(atNs = 0))
        clock.nowNs = minutes(5)
        // The close time is 15 min after the latest signal.
        assertThat(g.nextCloseInMs()).isEqualTo(minutes(10) / 1_000_000L)

        clock.nowNs = minutes(15)
        assertThat(g.nextCloseInMs()).isEqualTo(1L)
        g.closeIdle()
        assertThat(g.nextCloseInMs()).isNull()
    }

    @Test
    fun `a new finding closes the groups that became idle`() {
        val g = grouper(TestClock(0))
        val first = g.accept(finding(atNs = 0))
        val later = g.accept(finding(cell = lteCell(5_000), atNs = minutes(15, 1)))
        assertThat(later.closed.map { it.id }).containsExactly(first.group.id)
    }

    @Test
    fun `a late finding for a long idle time starts a group that closes at once`() {
        val clock = TestClock(minutes(60))
        val g = grouper(clock)
        val update = g.accept(finding(atNs = minutes(10)))
        assertThat(update.startedNewGroup).isTrue()
        assertThat(update.group.closeReason).isEqualTo(CloseReason.IDLE)
        assertThat(update.closed.map { it.id }).containsExactly(update.group.id)
        assertThat(g.openGroups()).isEmpty()
    }

    // Separation by SIM slot and cluster.

    @Test
    fun `the same cell on two SIM slots gives two groups`() {
        val g = grouper()
        val a = g.accept(finding(sim = SIM_0, atNs = 0))
        val b = g.accept(finding(sim = SIM_1, atNs = minutes(1)))
        assertThat(b.group.id).isNotEqualTo(a.group.id)
        assertThat(a.group.sim).isEqualTo(SIM_0)
        assertThat(b.group.sim).isEqualTo(SIM_1)
    }

    @Test
    fun `device-wide findings never join a SIM group`() {
        val g = grouper()
        val sim = g.accept(finding(sim = SIM_0, atNs = 0))
        val device = g.accept(finding(sim = SimSlot.DEVICE, atNs = minutes(1)))
        assertThat(device.group.id).isNotEqualTo(sim.group.id)
        assertThat(device.group.sim).isEqualTo(SimSlot.DEVICE)
    }

    @Test
    fun `cells of one eNodeB share a group, another eNodeB does not`() {
        val g = grouper()
        val a = g.accept(finding(cell = lteCell(256), atNs = 0))
        val b = g.accept(finding(cell = lteCell(300), atNs = minutes(1)))
        val c = g.accept(finding(cell = lteCell(512), atNs = minutes(2)))
        assertThat(b.group.id).isEqualTo(a.group.id)
        assertThat(c.group.id).isNotEqualTo(a.group.id)
        assertThat(a.group.clusterKey).isEqualTo("lte:001-01:enb:1")
        assertThat(c.group.clusterKey).isEqualTo("lte:001-01:enb:2")
    }

    @Test
    fun `nr cells share a group only when this phone's fixes put them on one site`() {
        val fixes = MapFixSource(
            mapOf(
                nrKey(100) to listOf(fixNorth(0.0)),
                nrKey(101) to listOf(fixNorth(20.0)),
                nrKey(102) to listOf(fixNorth(500.0)),
            ),
        )
        val g = grouper(fixes = fixes)
        val a = g.accept(finding(cell = nrCell(100), atNs = 0))
        val b = g.accept(finding(cell = nrCell(101), atNs = minutes(1)))
        val c = g.accept(finding(cell = nrCell(102), atNs = minutes(2)))
        val d = g.accept(finding(cell = nrCell(103), atNs = minutes(3)))
        assertThat(b.group.id).isEqualTo(a.group.id)
        assertThat(c.group.id).isNotEqualTo(a.group.id)
        // No fixes for cell 103: it is its own cluster.
        assertThat(d.group.clusterKey).isEqualTo("nr:001-01:cell:103")
        assertThat(d.group.id).isNotEqualTo(a.group.id)
    }

    // Unknown evidence never joins other evidence.

    @Test
    fun `a finding without a known cluster never joins a known cluster group`() {
        val g = grouper()
        val known = g.accept(finding(signalKey = "null_cipher", atNs = 0))
        val noCell = g.accept(finding(signalKey = "redirect_2g", cell = null, atNs = minutes(1)))
        val local = g.accept(finding(signalKey = "redirect_2g", cell = localCell(100, 5), atNs = minutes(2)))
        assertThat(noCell.group.id).isNotEqualTo(known.group.id)
        assertThat(noCell.group.clusterKey).isNull()
        // Same key, unknown cluster: a repeat, which counts once, so it may join.
        assertThat(local.group.id).isEqualTo(noCell.group.id)
        assertThat(g.openGroups().first().signalKeys).containsExactly("null_cipher")
    }

    @Test
    fun `unknown cluster findings with different signal keys never join each other`() {
        val g = grouper()
        val a = g.accept(finding(signalKey = "null_cipher", cell = null, atNs = 0))
        val b = g.accept(finding(signalKey = "redirect_2g", cell = null, atNs = minutes(1)))
        assertThat(b.group.id).isNotEqualTo(a.group.id)
        assertThat(a.group.signalKeys).containsExactly("null_cipher")
        assertThat(b.group.signalKeys).containsExactly("redirect_2g")
    }

    @Test
    fun `an unknown cluster finding never joins a known cluster group with the same key`() {
        val g = grouper()
        val known = g.accept(finding(signalKey = "null_cipher", atNs = 0))
        val unknown = g.accept(finding(signalKey = "null_cipher", cell = null, atNs = minutes(1)))
        assertThat(unknown.group.id).isNotEqualTo(known.group.id)
    }

    @Test
    fun `a no-cluster device finding repeats into one group, other keys stay apart`() {
        val g = grouper()
        val a = g.accept(finding(signalKey = "modem_restart", sim = SimSlot.DEVICE, clusterKey = Finding.NO_CLUSTER, atNs = 0))
        val b = g.accept(finding(signalKey = "modem_restart", sim = SimSlot.DEVICE, clusterKey = Finding.NO_CLUSTER, atNs = minutes(2)))
        val c = g.accept(finding(signalKey = "sim_command", sim = SimSlot.DEVICE, clusterKey = Finding.NO_CLUSTER, atNs = minutes(3)))
        assertThat(b.group.id).isEqualTo(a.group.id)
        assertThat(c.group.id).isNotEqualTo(a.group.id)
    }

    @Test
    fun `no-cluster finding is unknown even when it carries a cell`() {
        val g = grouper()
        val known = g.accept(finding(signalKey = "null_cipher", atNs = 0))
        val device = g.accept(finding(signalKey = "redirect_2g", clusterKey = Finding.NO_CLUSTER, atNs = minutes(1)))
        assertThat(device.group.id).isNotEqualTo(known.group.id)
        assertThat(device.group.clusterKey).isNull()
    }

    // Bounds.

    @Test
    fun `the open group limit evicts the group with the oldest activity and counts it`() {
        val g = grouper(config = GroupingConfig(maxOpenGroups = 2))
        val a = g.accept(finding(cell = lteCell(256), atNs = 0))
        val b = g.accept(finding(cell = lteCell(512), atNs = minutes(1)))
        // Group a gets newer activity, so b is now the oldest.
        g.accept(finding(cell = lteCell(256), atNs = minutes(2)))
        val c = g.accept(finding(cell = lteCell(768), atNs = minutes(3)))
        assertThat(c.closed.map { it.id }).containsExactly(b.group.id)
        assertThat(c.closed.single().closeReason).isEqualTo(CloseReason.EVICTED)
        assertThat(g.openGroups().map { it.id }).containsExactly(a.group.id, c.group.id).inOrder()
        assertThat(g.stats().evicted).isEqualTo(1)
    }

    @Test
    fun `eviction ties go to the lowest ID`() {
        val g = grouper(config = GroupingConfig(maxOpenGroups = 2))
        val a = g.accept(finding(cell = lteCell(256), atNs = 0))
        g.accept(finding(cell = lteCell(512), atNs = 0))
        val c = g.accept(finding(cell = lteCell(768), atNs = 0))
        assertThat(c.closed.map { it.id }).containsExactly(a.group.id)
    }

    @Test
    fun `the per-group limit drops the oldest repeat and keeps the first of each key`() {
        val g = grouper(config = GroupingConfig(maxFindingsPerGroup = 3))
        g.accept(finding(signalKey = "null_cipher", atNs = 0, evidenceSeq = 1))
        g.accept(finding(signalKey = "null_cipher", atNs = minutes(1), evidenceSeq = 2))
        g.accept(finding(signalKey = "null_cipher", atNs = minutes(2), evidenceSeq = 3))
        val update = g.accept(finding(signalKey = "redirect_2g", atNs = minutes(3), evidenceSeq = 4))
        assertThat(update.findingKept).isTrue()
        assertThat(update.group.findings.map { it.evidenceSeqs.single() }).containsExactly(1L, 3L, 4L).inOrder()
        assertThat(update.group.droppedFindings).isEqualTo(1)
        assertThat(g.stats().droppedFindings).isEqualTo(1)
    }

    @Test
    fun `a full group of distinct keys does not keep a new finding but counts it and extends the time`() {
        val g = grouper(config = GroupingConfig(maxFindingsPerGroup = 2))
        g.accept(finding(signalKey = "a", atNs = 0))
        g.accept(finding(signalKey = "b", atNs = minutes(1)))
        val update = g.accept(finding(signalKey = "c", atNs = minutes(2)))
        assertThat(update.findingKept).isFalse()
        assertThat(update.group.signalKeys).containsExactly("a", "b")
        assertThat(update.group.lastActivityNs).isEqualTo(minutes(2))
        assertThat(g.stats().droppedFindings).isEqualTo(1)
    }

    @Test
    fun `a full group of distinct keys replaces its lowest-class finding with a stronger one`() {
        val g = grouper(config = GroupingConfig(maxFindingsPerGroup = 2))
        g.accept(finding(signalKey = "new_tower", signalClass = SignalClass.WEAK, atNs = 0))
        g.accept(finding(signalKey = "redirect_2g", signalClass = SignalClass.MEDIUM, atNs = minutes(1)))
        val update = g.accept(finding(signalKey = "null_cipher", signalClass = SignalClass.STRONG, atNs = minutes(2)))
        assertThat(update.findingKept).isTrue()
        assertThat(update.group.signalKeys).containsExactly("null_cipher", "redirect_2g")
        assertThat(update.group.replacedFindings).isEqualTo(1)
        assertThat(update.group.droppedFindings).isEqualTo(0)
        assertThat(g.stats().replacedFindings).isEqualTo(1)
        // A weaker new finding replaces nothing and is counted as dropped.
        val weak = g.accept(finding(signalKey = "no_neighbours", signalClass = SignalClass.WEAK, atNs = minutes(3)))
        assertThat(weak.findingKept).isFalse()
        assertThat(weak.group.signalKeys).containsExactly("null_cipher", "redirect_2g")
        assertThat(g.stats().droppedFindings).isEqualTo(1)
    }

    // Unknown finding times.

    @Test
    fun `a far-future finding never moves now, so normal findings still group and nothing closes early`() {
        val clock = TestClock(0)
        val g = rawGrouper(clock)
        val first = g.accept(finding(atNs = 0))
        val future = g.accept(finding(signalKey = "redirect_2g", atNs = Long.MAX_VALUE))
        assertThat(future.group.closeReason).isEqualTo(CloseReason.UNKNOWN_TIME)
        assertThat(future.group.id).isNotEqualTo(first.group.id)
        assertThat(future.closed.map { it.id }).containsExactly(future.group.id)
        clock.nowNs = minutes(5)
        val next = g.accept(finding(signalKey = "imsi_paging", atNs = minutes(5)))
        assertThat(next.group.id).isEqualTo(first.group.id)
        assertThat(next.closed).isEmpty()
        assertThat(g.openGroups().map { it.id }).containsExactly(first.group.id)
        assertThat(g.stats().unknownTimeFindings).isEqualTo(1)
        assertThat(g.stats().closedIdle).isEqualTo(0)
    }

    @Test
    fun `a finding exactly one join window after the clock is trusted, one nanosecond more is not`() {
        val g = rawGrouper(TestClock(0))
        assertThat(g.accept(finding(atNs = minutes(10))).group.open).isTrue()
        val beyond = g.accept(finding(cell = lteCell(512), atNs = minutes(10) + 1))
        assertThat(beyond.group.closeReason).isEqualTo(CloseReason.UNKNOWN_TIME)
    }

    @Test
    fun `no finding joins a group with an unknown time`() {
        val clock = TestClock(0)
        val g = rawGrouper(clock)
        val future = g.accept(finding(atNs = minutes(60)))
        clock.nowNs = minutes(60)
        val later = g.accept(finding(atNs = minutes(60)))
        assertThat(later.group.id).isNotEqualTo(future.group.id)
        assertThat(later.group.open).isTrue()
    }

    @Test
    fun `the cluster lookup runs without the grouper lock`() {
        var otherThreadFinished = false
        lateinit var g: IncidentGrouper
        val source = ServingFixSource {
            val other = thread { g.stats() }
            other.join(5_000)
            otherThreadFinished = !other.isAlive
            listOf(fixNorth(0.0))
        }
        g = IncidentGrouper(TowerClusterer(source), TestClock(0), GroupingConfig())
        g.accept(finding(cell = nrCell(42), atNs = 0))
        assertThat(otherThreadFinished).isTrue()
    }

    // Order and time edge cases.

    @Test
    fun `a late finding inside the window joins and moves the start back`() {
        val g = grouper()
        val first = g.accept(finding(atNs = minutes(5)))
        val late = g.accept(finding(signalKey = "redirect_2g", atNs = minutes(1)))
        assertThat(late.group.id).isEqualTo(first.group.id)
        assertThat(late.group.firstNs).isEqualTo(minutes(1))
        assertThat(late.group.firstEpochMs).isLessThan(first.group.firstEpochMs)
        assertThat(late.group.lastNs).isEqualTo(minutes(5))
        assertThat(late.group.lastActivityNs).isEqualTo(minutes(5))
    }

    @Test
    fun `a finding more than 10 min before the group start starts a new group`() {
        val g = grouper()
        val first = g.accept(finding(atNs = minutes(20)))
        val early = g.accept(finding(atNs = minutes(9, 59)))
        assertThat(early.group.id).isNotEqualTo(first.group.id)
    }

    @Test
    fun `when two open groups match, the one with the latest activity wins`() {
        val g = grouper()
        val a = g.accept(finding(atNs = 0))
        val b = g.accept(finding(atNs = minutes(11)))
        // 9 min is inside the window of a (9 after 0) and of b (2 before 11).
        val c = g.accept(finding(atNs = minutes(9)))
        assertThat(b.group.id).isNotEqualTo(a.group.id)
        assertThat(c.group.id).isEqualTo(b.group.id)
    }

    @Test
    fun `extreme times never overflow or throw`() {
        val clock = TestClock(0)
        val g = rawGrouper(clock)
        // The clock at 0 is far more than 15 min after the lowest time, so that group closes at once.
        val low = g.accept(finding(atNs = Long.MIN_VALUE))
        assertThat(low.group.closeReason).isEqualTo(CloseReason.IDLE)
        // With the clock at the highest time, a join check must not wrap around.
        clock.nowNs = Long.MAX_VALUE
        val high = g.accept(finding(atNs = Long.MAX_VALUE))
        assertThat(high.group.id).isNotEqualTo(low.group.id)
        assertThat(high.group.open).isTrue()
        val next = g.accept(finding(atNs = Long.MAX_VALUE - minutes(1)))
        assertThat(next.group.id).isEqualTo(high.group.id)
        assertThat(saturatingAdd(Long.MAX_VALUE, 1)).isEqualTo(Long.MAX_VALUE)
        assertThat(saturatingAdd(Long.MIN_VALUE, -1)).isEqualTo(Long.MIN_VALUE)
        assertThat(saturatingAdd(5, -7)).isEqualTo(-2)
        assertThat(saturatingSub(Long.MAX_VALUE, Long.MIN_VALUE)).isEqualTo(Long.MAX_VALUE)
        assertThat(saturatingSub(Long.MIN_VALUE, Long.MAX_VALUE)).isEqualTo(Long.MIN_VALUE)
        assertThat(saturatingSub(5, 7)).isEqualTo(-2)
    }

    @Test
    fun `a finding from an earlier boot with a negative time groups normally`() {
        val g = grouper(TestClock(Long.MIN_VALUE))
        val a = g.accept(finding(atNs = -minutes(30)))
        val b = g.accept(finding(atNs = -minutes(25)))
        assertThat(b.group.id).isEqualTo(a.group.id)
    }

    @Test
    fun `IDs start at 1 and grow by one`() {
        val g = grouper()
        val ids = (0 until 3).map { g.accept(finding(cell = lteCell(256L * (it + 1)), atNs = 0)).group.id }
        assertThat(ids).containsExactly(1L, 2L, 3L).inOrder()
        assertThat(g.stats().groupsStarted).isEqualTo(3)
    }

    @Test
    fun `a returned snapshot does not change when the group changes later`() {
        val g = grouper()
        val first = g.accept(finding(atNs = 0))
        g.accept(finding(signalKey = "redirect_2g", atNs = minutes(1)))
        assertThat(first.group.findings).hasSize(1)
    }

    @Test
    fun `config rejects bad windows and limits`() {
        assertFailsWith<IllegalArgumentException> { GroupingConfig(joinWindowNs = 0) }
        assertFailsWith<IllegalArgumentException> { GroupingConfig(joinWindowNs = 10, closeAfterNs = 9) }
        assertFailsWith<IllegalArgumentException> { GroupingConfig(maxOpenGroups = 0) }
        assertFailsWith<IllegalArgumentException> { GroupingConfig(maxFindingsPerGroup = 0) }
    }

    @Test
    fun `defaults are a 10 min join window and a 15 min close time`() {
        val config = GroupingConfig()
        assertThat(config.joinWindowNs).isEqualTo(minutes(10))
        assertThat(config.closeAfterNs).isEqualTo(minutes(15))
    }
}
