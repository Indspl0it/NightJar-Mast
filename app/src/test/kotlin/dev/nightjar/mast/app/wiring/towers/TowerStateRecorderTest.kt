package dev.nightjar.mast.app.wiring.towers

import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.app.wiring.recorder.MemoryTowerDao
import dev.nightjar.mast.core.api.fakes.store.FakeCellStore
import dev.nightjar.mast.core.api.fakes.store.FakeIncidentStore
import dev.nightjar.mast.core.api.fakes.store.FakeTowerStateStore
import dev.nightjar.mast.core.api.fakes.store.FakeTowerStore
import dev.nightjar.mast.core.api.model.AreaKey
import dev.nightjar.mast.core.api.model.detection.SignalClass
import dev.nightjar.mast.core.api.model.detection.Verdict
import dev.nightjar.mast.core.api.model.entity.CellRole
import dev.nightjar.mast.core.api.model.entity.CellSighting
import dev.nightjar.mast.core.api.model.entity.TowerRecord
import dev.nightjar.mast.core.api.model.tower.TowerState
import dev.nightjar.mast.core.api.model.tower.TowerStateMark
import dev.nightjar.mast.core.api.model.tower.TowerStateSetter
import dev.nightjar.mast.core.api.store.TowerStateStore
import kotlinx.coroutines.test.runTest
import nightjar.contract.v1.NetType
import org.junit.Test

class TowerStateRecorderTest {
    private val tower = "lte:001-01:10:1"
    private val other = "lte:001-01:10:2"
    private val now = 50_000L

    private val incidents = FakeIncidentStore()
    private val states = FakeTowerStateStore()
    private val towers = FakeTowerStore()
    private val cells = FakeCellStore()
    private val recorder = TowerStateRecorder(incidents, states, towers, cells, { now })

    private suspend fun threat(cellKey: String) {
        incidents.upsert(
            testIncident(
                Verdict.LIKELY_ATTACK,
                listOf(cellKey),
                listOf(testFinding(SignalClass.STRONG, "k1", cellKey), testFinding(SignalClass.STRONG, "k2", cellKey)),
            ),
        )
    }

    @Test
    fun threatLevelEvidenceStoresTheAppMarkWithTheTimeAndTheTowerArea() = runTest {
        threat(tower)

        assertThat(recorder.record()).isEqualTo(1)

        val mark = states.mark(tower)
        assertThat(mark?.state).isEqualTo(TowerState.UNTRUSTED)
        assertThat(mark?.setBy).isEqualTo(TowerStateSetter.APP)
        assertThat(mark?.setAtMs).isEqualTo(now)
        assertThat(mark?.areaKey).isEqualTo(AreaKey.tower("001-01", 10L))
    }

    @Test
    fun theAreaIsTheGpsAreaOfTheNewestPositionedSighting() = runTest {
        threat(tower)
        cells.upsertSighting(CellSighting(tsMs = 10L, sim = null, cellKey = tower, role = CellRole.SERVING, lat = 42.605, lon = -5.603))
        cells.upsertSighting(CellSighting(tsMs = 20L, sim = null, cellKey = tower, role = CellRole.SERVING))

        recorder.record()

        assertThat(states.mark(tower)?.areaKey).isEqualTo(AreaKey.gps(42.605, -5.603))
    }

    @Test
    fun suspectLevelEvidenceStoresNoMark() = runTest {
        incidents.upsert(testIncident(Verdict.WORTH_A_LOOK, listOf(tower), listOf(testFinding(SignalClass.STRONG, "k1", tower))))

        assertThat(recorder.record()).isEqualTo(0)
        assertThat(states.allMarks()).isEmpty()
    }

    @Test
    fun anInfoIncidentStoresNoMark() = runTest {
        incidents.upsert(
            testIncident(
                Verdict.INFO,
                listOf(tower),
                listOf(testFinding(SignalClass.STRONG, "k1", tower), testFinding(SignalClass.STRONG, "k2", tower)),
            ),
        )

        assertThat(recorder.record()).isEqualTo(0)
    }

    @Test
    fun aRunTwiceStoresOneMarkAndKeepsTheFirstTime() = runTest {
        threat(tower)
        val first = TowerStateRecorder(incidents, states, towers, cells, { 10_000L })
        val second = TowerStateRecorder(incidents, states, towers, cells, { 90_000L })

        assertThat(first.record()).isEqualTo(1)
        assertThat(second.record()).isEqualTo(0)

        assertThat(states.mark(tower)?.setAtMs).isEqualTo(10_000L)
    }

    @Test
    fun theMarkStaysWhenTheIncidentIsGone() = runTest {
        threat(tower)
        recorder.record()
        // The incident ages out: the same marks, an incident store that holds nothing.
        val later = TowerStateRecorder(FakeIncidentStore(), states, towers, cells, { now })

        assertThat(later.record()).isEqualTo(0)
        assertThat(states.mark(tower)).isNotNull()
        assertThat(states.mark(tower)?.setBy).isEqualTo(TowerStateSetter.APP)
    }

    @Test
    fun aTowerThatTheUserMarkedGetsNoAppMark() = runTest {
        threat(tower)
        threat(other)
        towers.upsertAll(
            listOf(TowerRecord(radio = NetType.NET_TYPE_LTE, mcc = 1, mnc = 1, area = 10L, cid = 1L, trust = "{\"user\":\"trusted\"}")),
        )

        recorder.record()

        assertThat(states.mark(tower)).isNull()
        assertThat(states.mark(other)).isNotNull()
    }

    private fun towerRecord(trust: String?) =
        TowerRecord(radio = NetType.NET_TYPE_LTE, mcc = 1, mnc = 1, area = 10L, cid = 1L, trust = trust)

    @Test
    fun aMarkThatTheUserRemovesBringsTheAppMarkBackWithoutANewAlert() = runTest {
        threat(tower)
        towers.upsertAll(listOf(towerRecord("{\"user\":\"untrusted\"}")))
        assertThat(recorder.record()).isEqualTo(0)
        assertThat(states.mark(tower)).isNull()

        // The user removes the mark. The alerts are the same, so only the user marks changed.
        towers.upsertAll(listOf(towerRecord(null)))

        assertThat(recorder.record()).isEqualTo(1)
        val mark = states.mark(tower)
        assertThat(mark?.state).isEqualTo(TowerState.UNTRUSTED)
        assertThat(mark?.setBy).isEqualTo(TowerStateSetter.APP)
    }

    @Test
    fun aTrustedMarkThatTheUserRemovesBringsTheAppMarkBackWithoutANewAlert() = runTest {
        threat(tower)
        towers.upsertAll(listOf(towerRecord("{\"user\":\"trusted\"}")))
        assertThat(recorder.record()).isEqualTo(0)

        towers.upsertAll(listOf(towerRecord(null)))

        assertThat(recorder.record()).isEqualTo(1)
        assertThat(states.mark(tower)?.setBy).isEqualTo(TowerStateSetter.APP)
    }

    @Test
    fun aMarkThatTheUserAddsAfterTheAppMarkChangesNothing() = runTest {
        threat(tower)
        assertThat(recorder.record()).isEqualTo(1)

        towers.upsertAll(listOf(towerRecord("{\"user\":\"untrusted\"}")))

        assertThat(recorder.record()).isEqualTo(0)
        assertThat(states.mark(tower)?.setBy).isEqualTo(TowerStateSetter.APP)
    }

    @Test
    fun aChangeOfTheUserMarkOfAnotherTowerReadsNoTowerState() = runTest {
        val counting = CountingStates()
        val counted = TowerStateRecorder(incidents, counting, towers, cells, { now })
        threat(tower)
        assertThat(counted.record()).isEqualTo(1)
        val readsAfterFirst = counting.markReads

        // A tower that has no Threat evidence gets a user mark: not a candidate, so nothing is read.
        towers.upsertAll(
            listOf(TowerRecord(radio = NetType.NET_TYPE_LTE, mcc = 1, mnc = 1, area = 10L, cid = 9L, trust = "{\"user\":\"untrusted\"}")),
        )

        assertThat(counted.record()).isEqualTo(0)
        assertThat(counting.markReads).isEqualTo(readsAfterFirst)
    }

    @Test
    fun noIncidentsStoreNothing() = runTest {
        assertThat(recorder.record()).isEqualTo(0)
    }

    @Test
    fun theUsersDecisionKeepsTheOldEvidenceFromMarkingTheTowerAgain() = runTest {
        threat(tower)
        assertThat(recorder.record()).isEqualTo(1)
        // The user takes the mark off at 5 000: the incident (time 1 000) is older than the decision.
        states.recordUserDecision(tower, 5_000L)
        // Another incident of another tower starts a new run; the evidence of `tower` is the same old evidence.
        threat(other)

        assertThat(recorder.record()).isEqualTo(1)

        assertThat(states.mark(other)?.setBy).isEqualTo(TowerStateSetter.APP)
        val decision = states.mark(tower)
        assertThat(decision?.setBy).isEqualTo(TowerStateSetter.USER)
        assertThat(decision?.setAtMs).isEqualTo(5_000L)
    }

    @Test
    fun threatEvidenceThatIsNewerThanTheDecisionMarksTheTowerAgain() = runTest {
        threat(tower)
        recorder.record()
        states.recordUserDecision(tower, 5_000L)
        incidents.upsert(
            testIncident(
                Verdict.LIKELY_ATTACK,
                listOf(tower),
                listOf(
                    testFinding(SignalClass.STRONG, "k3", tower, tsEpochMs = 9_000L),
                    testFinding(SignalClass.STRONG, "k4", tower, tsEpochMs = 9_000L),
                ),
                startMs = 9_000L,
            ),
        )

        assertThat(recorder.record()).isEqualTo(1)

        val mark = states.mark(tower)
        assertThat(mark?.setBy).isEqualTo(TowerStateSetter.APP)
        assertThat(mark?.state).isEqualTo(TowerState.UNTRUSTED)
        assertThat(mark?.setAtMs).isEqualTo(now)
    }

    @Test
    fun oneNewSignalAfterTheDecisionIsNotEnoughToMarkTheTower() = runTest {
        threat(tower)
        recorder.record()
        states.recordUserDecision(tower, 5_000L)
        incidents.upsert(
            testIncident(
                Verdict.WORTH_A_LOOK,
                listOf(tower),
                listOf(testFinding(SignalClass.STRONG, "k3", tower, tsEpochMs = 9_000L)),
                startMs = 9_000L,
            ),
        )

        assertThat(recorder.record()).isEqualTo(0)

        assertThat(states.mark(tower)?.setBy).isEqualTo(TowerStateSetter.USER)
    }

    @Test
    fun anIncidentWithoutCellKeysOnItsSignalsCountsByItsEndTimeAgainstTheDecision() = runTest {
        states.recordUserDecision(tower, 5_000L)
        incidents.upsert(testIncident(Verdict.LIKELY_ATTACK, listOf(tower), emptyList(), startMs = 1_000L))
        assertThat(recorder.record()).isEqualTo(0)

        incidents.upsert(testIncident(Verdict.LIKELY_ATTACK, listOf(tower), emptyList(), startMs = 8_000L))
        assertThat(recorder.record()).isEqualTo(1)
        assertThat(states.mark(tower)?.setBy).isEqualTo(TowerStateSetter.APP)
    }

    @Test
    fun aFloodOfInfoIncidentsNeverPushesTheThreatOutOfTheRead() = runTest {
        threat(tower)
        repeat(600) { n ->
            incidents.upsert(
                testIncident(Verdict.INFO, listOf(other), listOf(testFinding(SignalClass.WEAK, "w$n", other)), startMs = 2_000L + n),
            )
        }

        assertThat(recorder.record()).isEqualTo(1)
        assertThat(states.mark(tower)).isNotNull()
    }

    @Test
    fun aChangeThatLeavesTheAlertsAsTheyWereReadsNoTower() = runTest {
        val counting = CountingStates()
        val counted = TowerStateRecorder(incidents, counting, towers, cells, { now })
        threat(tower)
        assertThat(counted.record()).isEqualTo(1)
        val readsAfterFirst = counting.markReads

        // An Info incident came: the table changed, the alert incidents did not.
        incidents.upsert(testIncident(Verdict.INFO, listOf(other), listOf(testFinding(SignalClass.WEAK, "w1", other))))

        assertThat(counted.record()).isEqualTo(0)
        assertThat(counting.markReads).isEqualTo(readsAfterFirst)
        // A new alert changes the alerts: the run reads again.
        threat(other)
        assertThat(counted.record()).isEqualTo(1)
        assertThat(counting.markReads).isGreaterThan(readsAfterFirst)
    }

    /** A tower state store that counts its reads of marks. */
    private class CountingStates(private val inner: FakeTowerStateStore = FakeTowerStateStore()) :
        TowerStateStore by inner {
        var markReads = 0

        override suspend fun marks(cellKeys: Collection<String>): Map<String, TowerStateMark> {
            markReads++
            return inner.marks(cellKeys)
        }
    }
}
