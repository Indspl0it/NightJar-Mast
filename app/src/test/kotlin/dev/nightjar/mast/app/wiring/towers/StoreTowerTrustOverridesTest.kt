package dev.nightjar.mast.app.wiring.towers

import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.app.wiring.recorder.MemoryTowerDao
import dev.nightjar.mast.core.api.fakes.store.FakeCellStore
import dev.nightjar.mast.core.api.fakes.store.FakeIncidentStore
import dev.nightjar.mast.core.api.fakes.store.FakeTowerStateStore
import dev.nightjar.mast.core.api.fakes.store.FakeTowerStore
import dev.nightjar.mast.core.api.model.CellKeys
import dev.nightjar.mast.core.api.model.detection.SignalClass
import dev.nightjar.mast.core.api.model.detection.Verdict
import dev.nightjar.mast.core.api.model.tower.TowerState
import dev.nightjar.mast.core.api.model.tower.TowerStateSetter
import dev.nightjar.mast.store.api.TowerRow
import kotlinx.coroutines.test.runTest
import org.junit.Test

class StoreTowerTrustOverridesTest {
    private val key = "gsm:001-01:1234:5678"
    private val dao = MemoryTowerDao()
    private val states = FakeTowerStateStore()
    private var now = 9_000L
    private val store = StoreTowerTrustOverrides(dao, states, { now })

    private fun trust(): String? = dao.towers.single().trust

    @Test
    fun `marking untrusted creates the own row and stores the user stage`() = runTest {
        store.markUntrusted(key)

        assertThat(dao.towers.single().source).isEqualTo(TowerRow.SOURCE_OWN)
        assertThat(trust()).isEqualTo("{\"user\":\"untrusted\"}")
    }

    @Test
    fun `marking trusted replaces the app mark by a user decision row with the time of the decision`() = runTest {
        states.markUntrustedByApp(key, null, 5L)

        store.markTrusted(key)

        assertThat(trust()).isEqualTo("{\"user\":\"trusted\"}")
        // The row, not a deletion, keeps the old evidence from marking the tower again.
        val row = states.mark(key)
        assertThat(row?.setBy).isEqualTo(TowerStateSetter.USER)
        assertThat(row?.setAtMs).isEqualTo(9_000L)
    }

    @Test
    fun `removing the app mark stores the decision, marks nothing trusted and keeps the tower rows as they are`() = runTest {
        states.markUntrustedByApp(key, null, 5L)

        store.dismissAppMark(key)

        val row = states.mark(key)
        assertThat(row?.setBy).isEqualTo(TowerStateSetter.USER)
        assertThat(row?.state).isEqualTo(TowerState.KNOWN)
        assertThat(row?.setAtMs).isEqualTo(9_000L)
        // No trust choice was made: the tower rows are untouched.
        assertThat(dao.towers).isEmpty()
    }

    @Test
    fun `removing the app mark of a tower that has no mark still stores the decision, and a key that is not a cell key is refused`() = runTest {
        store.dismissAppMark(key)
        assertThat(states.mark(key)?.setBy).isEqualTo(TowerStateSetter.USER)

        val failure = runCatching { store.dismissAppMark("not a key") }.exceptionOrNull()

        assertThat(failure).isInstanceOf(IllegalArgumentException::class.java)
    }

    @Test
    fun `the evidence that was there when the user trusted the tower does not mark it again`() = runTest {
        states.markUntrustedByApp(key, null, 5L)
        store.markTrusted(key)
        val incidents = FakeIncidentStore()
        incidents.upsert(
            testIncident(
                Verdict.LIKELY_ATTACK,
                listOf(key),
                listOf(testFinding(SignalClass.STRONG, "k1", key), testFinding(SignalClass.STRONG, "k2", key)),
            ),
        )
        val recorder = TowerStateRecorder(incidents, states, FakeTowerStore(), FakeCellStore()) { 20_000L }

        assertThat(recorder.record()).isEqualTo(0)
        assertThat(states.mark(key)?.setBy).isEqualTo(TowerStateSetter.USER)
    }

    @Test
    fun `marking untrusted and clearing a mark leave the app mark as it is`() = runTest {
        states.markUntrustedByApp(key, null, 5L)

        store.markUntrusted(key)
        store.clearUntrusted(key)

        assertThat(states.mark(key)?.setAtMs).isEqualTo(5L)
    }

    @Test
    fun `a tower with no global ID cannot be marked and the app mark stays`() = runTest {
        states.markUntrustedByApp("lte:001-01:1:1", null, 5L)

        runCatching { store.markTrusted(CellKeys.local("lte", 100, 7)) }

        assertThat(states.mark("lte:001-01:1:1")).isNotNull()
    }

    @Test
    fun `an untrusted mark replaces a trusted choice, and the other stages stay`() = runTest {
        dao.upsertTower(TowerRow(radio = "gsm", mcc = 1, mnc = 1, area = 1234, cid = 5678, trust = "{\"user\":\"trusted\",\"seen\":true}"))

        store.markUntrusted(key)

        assertThat(trust()).isEqualTo("{\"user\":\"untrusted\",\"seen\":true}")
    }

    @Test
    fun `clearing the untrusted mark removes only the user stage`() = runTest {
        dao.upsertTower(TowerRow(radio = "gsm", mcc = 1, mnc = 1, area = 1234, cid = 5678, trust = "{\"user\":\"untrusted\",\"seen\":true}"))

        store.clearUntrusted(key)

        assertThat(trust()).isEqualTo("{\"seen\":true}")
    }

    @Test
    fun `clearing the untrusted mark leaves a trusted choice alone`() = runTest {
        store.markTrusted(key)

        store.clearUntrusted(key)

        assertThat(trust()).isEqualTo("{\"user\":\"trusted\"}")
    }

    @Test
    fun `clearing the trusted choice leaves an untrusted mark alone`() = runTest {
        store.markUntrusted(key)

        store.clearTrusted(key)

        assertThat(trust()).isEqualTo("{\"user\":\"untrusted\"}")
    }

    @Test
    fun `clearing a mark of a tower with no row changes nothing`() = runTest {
        store.clearUntrusted(key)

        assertThat(dao.towers).isEmpty()
    }

    @Test
    fun `a 3 digit MNC with a leading zero keeps its digit count in the mark and the mark reads back as the same cell`() = runTest {
        val key3 = "lte:001-004:7:9"

        store.markUntrusted(key3)

        assertThat(dao.towers.single().mnc).isEqualTo(4)
        assertThat(trust()).isEqualTo("{\"mnc_digits\":3,\"user\":\"untrusted\"}")
        assertThat(UntrustedTowerMarks.marksOf(dao.towers).single().cellKey).isEqualTo(key3)

        store.clearUntrusted(key3)

        // The digit stage goes with the mark.
        assertThat(trust()).isNull()
    }

    @Test
    fun `a 3 digit MNC without a leading zero and a 2 digit MNC add no digit stage`() = runTest {
        store.markUntrusted("lte:001-260:7:9")
        store.markUntrusted("gsm:001-01:1:2")

        assertThat(dao.towers.map { it.trust }).containsExactly("{\"user\":\"untrusted\"}", "{\"user\":\"untrusted\"}")
        assertThat(UntrustedTowerMarks.marksOf(dao.towers).map { it.cellKey })
            .containsExactly("lte:001-260:7:9", "gsm:001-01:1:2")
    }

    @Test
    fun `a cell without a global ID cannot be marked`() = runTest {
        val failure = runCatching { store.markUntrusted("gsm:local:62:21") }.exceptionOrNull()

        assertThat(failure).isInstanceOf(IllegalArgumentException::class.java)
        assertThat(dao.towers).isEmpty()
    }
}
