package dev.nightjar.mast.alerts.pipeline

import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.alerts.decide.Decision
import dev.nightjar.mast.alerts.decide.HoldUntil
import dev.nightjar.mast.alerts.decide.TestIncidents
import dev.nightjar.mast.alerts.decide.TestIncidents.SIM_1
import dev.nightjar.mast.alerts.decide.TestIncidents.SIM_2
import dev.nightjar.mast.alerts.decide.TestIncidents.T0
import dev.nightjar.mast.core.api.model.detection.IncidentId
import dev.nightjar.mast.core.api.model.detection.Verdict
import dev.nightjar.mast.dal.api.plugin.SimSlot
import kotlinx.coroutines.test.runTest
import org.junit.Test

/** The digest store on the notification log: held rows in, digest rows out. */
class LogDigestStoreTest {
    private val log = FakeNotificationLog()
    private val incidents = FakeIncidents()
    private val store = LogDigestStore(log, incidents)

    private suspend fun hold(id: Long, sims: Set<SimSlot>, atMs: Long, verdict: Int? = Verdict.WORTH_A_LOOK.code): Long {
        val entry = Decision.Hold(IncidentId(id), Verdict.WORTH_A_LOOK, sims, HoldUntil.DIGEST, closed = false).log
        return log.insert(NotificationLogRow.of(entry, IncidentId(id), atMs, deliveredMs = null).copy(verdict = verdict))
    }

    @Test
    fun `held rows become digest items with the incident state of now`() = runTest {
        incidents.byId[1] = TestIncidents.incident(id = 1, verdict = Verdict.WORTH_A_LOOK, sims = setOf(SIM_1))
        incidents.byId[2] = TestIncidents.incident(id = 2, verdict = Verdict.WORTH_A_LOOK, sims = setOf(SIM_1, SIM_2), open = false)
        val a = hold(1, setOf(SIM_1), T0 + 2)
        val b = hold(2, setOf(SIM_1, SIM_2), T0 + 1)

        val items = store.held()
        assertThat(items.map { it.rowId }).containsExactly(b, a).inOrder()
        assertThat(items[0].closed).isTrue()
        assertThat(items[0].sims).containsExactly(SIM_1, SIM_2)
        assertThat(items[1].closed).isFalse()
        assertThat(items[1].verdict).isEqualTo(Verdict.WORTH_A_LOOK)
    }

    @Test
    fun `an incident that cannot be read counts as open with the SIM of the row`() = runTest {
        incidents.failing += 1
        hold(1, setOf(SIM_2), T0)
        hold(2, setOf(SIM_1, SIM_2), T0 + 1, verdict = 99)
        hold(3, setOf(SimSlot.DEVICE), T0 + 2, verdict = null)

        val items = store.held()
        assertThat(items.map { it.closed }).containsExactly(false, false, false)
        assertThat(items[0].sims).containsExactly(SIM_2)
        assertThat(items[1].sims).isEmpty()
        assertThat(items[1].verdict).isEqualTo(Verdict.WORTH_A_LOOK)
        assertThat(items[2].sims).containsExactly(SimSlot.DEVICE)
        assertThat(items[2].verdict).isEqualTo(Verdict.WORTH_A_LOOK)
    }

    @Test
    fun `rows without an incident, delivered rows and rows of a digest are not held`() = runTest {
        log.insert(NotificationLogRow(T0, null, null, "suppressed", null, 1, "frequency"))
        val delivered = hold(2, setOf(SIM_1), T0)
        log.markDelivered(delivered, T0 + 1)
        log.insert(NotificationLogRow(T0, 3, 0, "suppressed", null, 1, "emergency"))
        assertThat(store.held()).isEmpty()
    }

    @Test
    fun `marking a digest sets the digest ID on each item once`() = runTest {
        hold(1, setOf(SIM_1), T0)
        hold(1, setOf(SIM_1), T0 + 1)
        val items = store.held()
        val digestId = store.markDigested(items + items.first(), atMs = T0 + 100, delivered = false)

        assertThat(log.rows.filter { it.digestId == digestId }).hasSize(3)
        val digestRow = log.rows.single { it.id == digestId }.row
        assertThat(digestRow.kind).isEqualTo("digest")
        assertThat(digestRow.deliveredMs).isNull()
        assertThat(store.held()).isEmpty()
    }

    @Test
    fun `sim_id values map to SIM slots`() {
        assertThat(NotificationLogRow.simIdOf(setOf(SIM_2))).isEqualTo(1L)
        assertThat(NotificationLogRow.simIdOf(setOf(SimSlot.DEVICE))).isEqualTo(-1L)
        assertThat(NotificationLogRow.simIdOf(setOf(SIM_1, SIM_2))).isNull()
        assertThat(LogDigestStore.simsOf(0)).containsExactly(SIM_1)
        assertThat(LogDigestStore.simsOf(-1)).containsExactly(SimSlot.DEVICE)
        assertThat(LogDigestStore.simsOf(null)).isEmpty()
        assertThat(LogDigestStore.simsOf(-5)).isEmpty()
        assertThat(LogDigestStore.simsOf(Long.MAX_VALUE)).isEmpty()
    }
}
