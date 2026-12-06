package dev.nightjar.mast.correlation.incident

import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.core.api.model.detection.Finding
import dev.nightjar.mast.core.api.model.detection.IncidentType
import dev.nightjar.mast.core.api.model.detection.SignalClass
import dev.nightjar.mast.core.api.model.detection.Verdict
import dev.nightjar.mast.correlation.group.CloseReason
import dev.nightjar.mast.correlation.verdict.CELL_A
import dev.nightjar.mast.correlation.verdict.verdictFinding
import dev.nightjar.mast.dal.api.plugin.SimSlot
import java.time.ZoneOffset
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.Test

/**
 * A medium or strong signal opens an incident of any verdict. A counted weak signal opens an Info
 * incident: SIM-level and device-level findings (no tower) as well as tower-level ones. Weak
 * signals never open or raise an alert-level incident, and an Info incident never notifies.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class WeakSignalOpeningTest {
    private val store = MemoryIncidentStore()
    private val clock = TestWallClock()
    private val manager = IncidentManager(store, testSelector, testClassify, clock, zone = { ZoneOffset.UTC })

    private fun TestScope.collect(): MutableList<IncidentEvent> {
        val events = mutableListOf<IncidentEvent>()
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { manager.events().toList(events) }
        return events
    }

    private fun weak(
        minute: Int,
        sim: SimSlot = SIM_0,
        key: String = "weak_sign",
        type: IncidentType = IncidentType.ENCRYPTION_OFF,
    ) = finding(key, SignalClass.WEAK, minute, sim, type = type)

    private fun corroboration(minute: Int) = finding("corroboration_sign", SignalClass.CORROBORATION, minute)

    /** A finding on the synthetic serving cell, so a weak signal sits on the tower of a medium one. */
    private fun onCell(key: String, signalClass: SignalClass, minute: Int): Finding = verdictFinding(
        key = key,
        signalClass = signalClass,
        cell = CELL_A,
        atNs = minute * MINUTE_MS * 1_000_000L,
        sim = SIM_0,
        incidentType = IncidentType.FORCED_2G,
    )

    // Every analyzer class of case opens an Info row.

    @Test
    fun aTowerLevelWeakSignalOpensAnInfoIncident() = runTest {
        val events = collect()
        manager.onGroup(group(1, listOf(weak(2))))

        val incident = store.all.single()
        assertThat(incident.verdict).isEqualTo(Verdict.INFO)
        assertThat(incident.verdictBeforeGates).isEqualTo(Verdict.INFO)
        assertThat(incident.sims).containsExactly(SIM_0)
        assertThat(incident.signals.map { it.signalClass }).containsExactly(SignalClass.WEAK)
        assertThat(manager.heldBackGroupCount()).isEqualTo(0L)
        assertThat(manager.status.value.verdict).isEqualTo(StatusVerdict.ALL_CLEAR)
        assertThat(events.intents()).isEmpty()
    }

    @Test
    fun aSimLevelWeakSignalWithNoTowerOpensAnInfoIncident() = runTest {
        val events = collect()
        val suci = weak(2, SIM_1, key = "suci_null_scheme", type = IncidentType.SIM_ID_REQUESTED)
        manager.onGroup(group(1, listOf(suci), cluster = null))

        val incident = store.all.single()
        assertThat(incident.verdict).isEqualTo(Verdict.INFO)
        assertThat(incident.type).isEqualTo(IncidentType.SIM_ID_REQUESTED)
        assertThat(incident.sims).containsExactly(SIM_1)
        assertThat(incident.cells).isEmpty()
        assertThat(events.intents()).isEmpty()
        assertThat(manager.status.value.verdict).isEqualTo(StatusVerdict.ALL_CLEAR)
    }

    @Test
    fun aDeviceLevelWeakSignalOpensAnInfoIncident() = runTest {
        val events = collect()
        manager.onGroup(
            group(
                1,
                listOf(weak(2, SimSlot.DEVICE, key = "unexpected_modem_client", type = IncidentType.DEVICE_INTEGRITY)),
                cluster = null,
            ),
        )

        val incident = store.all.single()
        assertThat(incident.verdict).isEqualTo(Verdict.INFO)
        assertThat(incident.type).isEqualTo(IncidentType.DEVICE_INTEGRITY)
        assertThat(incident.sims).containsExactly(SimSlot.DEVICE)
        assertThat(events.intents()).isEmpty()
    }

    @Test
    fun aGroupOfWeakAndCorroborationSignalsOpensOneInfoIncidentThatKeepsBoth() = runTest {
        val findings = listOf(weak(1), corroboration(3))
        manager.onGroup(group(1, findings))
        manager.onGroup(group(1, findings, closed = CloseReason.IDLE))

        val incident = store.all.single()
        assertThat(incident.verdict).isEqualTo(Verdict.INFO)
        assertThat(incident.open).isFalse()
        assertThat(incident.signals.map { it.signalClass })
            .containsExactly(SignalClass.WEAK, SignalClass.CORROBORATION)
        assertThat(manager.status.value.verdict).isEqualTo(StatusVerdict.ALL_CLEAR)
    }

    // What opens nothing.

    @Test
    fun aCorroborationSignalAloneOpensNoIncident() = runTest {
        manager.onGroup(group(1, listOf(corroboration(2))))

        assertThat(store.all).isEmpty()
        assertThat(manager.trackedIncidents()).isEmpty()
        assertThat(manager.heldBackGroupCount()).isEqualTo(1L)
    }

    @Test
    fun aWeakSignalThatDoesNotCountOpensNoIncident() = runTest {
        val learning = IncidentManager(store, testSelector, testClassify, clock, learningCapped = { true })

        learning.onGroup(group(1, listOf(weak(2))))

        assertThat(store.all).isEmpty()
        assertThat(learning.heldBackGroupCount()).isEqualTo(1L)
    }

    // Weak signals join alert-level incidents and never raise them.

    @Test
    fun aWeakGroupJoinsAnIncidentOfTheSameSimAndTower() = runTest {
        manager.onGroup(group(1, listOf(redirect(2))))
        manager.onGroup(group(2, listOf(weak(10))))

        val incident = store.all.single()
        assertThat(incident.foldCount).isEqualTo(2)
        assertThat(incident.signals.map { it.signalClass }).containsExactly(SignalClass.MEDIUM, SignalClass.WEAK)
        assertThat(manager.heldBackGroupCount()).isEqualTo(0L)
    }

    @Test
    fun aWeakGroupNeverRaisesTheAlertIncidentItJoins() = runTest {
        val events = collect()
        manager.onGroup(group(1, listOf(nullCipher(2))))
        assertThat(store.all.single().verdict).isEqualTo(Verdict.WORTH_A_LOOK)

        for (i in 0 until 4) manager.onGroup(group(2L + i, listOf(weak(5 + i, key = "weak_$i"))))

        val incident = store.all.single()
        assertThat(incident.verdict).isEqualTo(Verdict.WORTH_A_LOOK)
        assertThat(incident.foldCount).isEqualTo(5)
        // Only the opening of the alert incident notified.
        assertThat(events.intents()).hasSize(1)
    }

    @Test
    fun manyDistinctWeakSignalsStayInfo() = runTest {
        val events = collect()
        val findings = (0 until 6).map { weak(it + 1, key = "weak_$it") }
        manager.onGroup(group(1, findings))
        manager.onGroup(group(1, findings, closed = CloseReason.IDLE))

        val incident = store.all.single()
        assertThat(incident.verdict).isEqualTo(Verdict.INFO)
        assertThat(manager.status.value.verdict).isEqualTo(StatusVerdict.ALL_CLEAR)
        assertThat(events.intents()).isEmpty()
    }

    @Test
    fun aMediumSignalThatJoinsAnInfoGroupOpensTheAlertWithEveryFinding() = runTest {
        manager.onGroup(group(1, listOf(weak(1))))
        assertThat(store.all.single().verdict).isEqualTo(Verdict.INFO)

        manager.onGroup(group(1, listOf(weak(1), redirect(2))))

        val incident = store.all.single()
        assertThat(incident.signals.map { it.signalClass })
            .containsExactly(SignalClass.WEAK, SignalClass.MEDIUM)
    }

    @Test
    fun aMediumGroupTakesOverTheInfoIncidentOfThatTowerAndTheWeakSignalCounts() = runTest {
        val events = collect()
        manager.onGroup(group(1, listOf(onCell("no_neighbours", SignalClass.WEAK, 1))))
        assertThat(store.all.single().verdict).isEqualTo(Verdict.INFO)
        assertThat(events.intents()).isEmpty()

        manager.onGroup(group(2, listOf(onCell("no_service_good_signal", SignalClass.MEDIUM, 5))))

        // One incident: a medium signal with a weak signal on its tower is Worth a look. The rise
        // notifies once, and the weak signal alone never did.
        val incident = store.all.single()
        assertThat(incident.verdict).isEqualTo(Verdict.WORTH_A_LOOK)
        assertThat(incident.signals.map { it.signalClass }).containsExactly(SignalClass.WEAK, SignalClass.MEDIUM)
        assertThat(events.intents()).hasSize(1)
    }

    @Test
    fun aStrongSignalStillOpensAnIncidentAlone() = runTest {
        manager.onGroup(group(1, listOf(nullCipher(2))))

        assertThat(store.all.single().verdict).isEqualTo(Verdict.WORTH_A_LOOK)
        assertThat(manager.heldBackGroupCount()).isEqualTo(0L)
    }

    // Where a weak group goes when no alert-level incident takes it.

    @Test
    fun aWeakGroupOnAnotherTowerOpensItsOwnInfoIncident() = runTest {
        manager.onGroup(group(1, listOf(redirect(2))))
        manager.onGroup(group(2, listOf(weak(10)), cluster = CLUSTER_Y))

        assertThat(store.all).hasSize(2)
        assertThat(store.all.first().foldCount).isEqualTo(1)
        assertThat(store.all.last().verdict).isEqualTo(Verdict.INFO)
        assertThat(manager.heldBackGroupCount()).isEqualTo(0L)
    }

    @Test
    fun aWeakGroupOnAnotherSimOpensItsOwnInfoIncident() = runTest {
        manager.onGroup(group(1, listOf(redirect(2))))
        manager.onGroup(group(2, listOf(weak(10, SIM_1))))

        assertThat(store.all.map { it.sims.single() }).containsExactly(SIM_0, SIM_1)
        assertThat(store.all.single { it.sims == setOf(SIM_1) }.verdict).isEqualTo(Verdict.INFO)
    }

    @Test
    fun aWeakGroupWithNoTowerDoesNotJoinAnAlertIncidentOfTheSim() = runTest {
        manager.onGroup(group(1, listOf(redirect(2))))
        manager.onGroup(group(2, listOf(weak(10)), cluster = null))

        assertThat(store.all).hasSize(2)
        assertThat(store.all.first().foldCount).isEqualTo(1)
        assertThat(store.all.last().verdict).isEqualTo(Verdict.INFO)
    }

    @Test
    fun aWeakGroupAfterTheFoldWindowOpensANewInfoIncident() = runTest {
        manager.onGroup(group(1, listOf(redirect(2))))
        manager.onGroup(group(2, listOf(weak(2 + 31 + 1))))

        assertThat(store.all).hasSize(2)
        assertThat(store.all.first().foldCount).isEqualTo(1)
    }

    // Info incidents fold.

    @Test
    fun repeatsOfASimLevelFindingFoldIntoOneInfoIncident() = runTest {
        val events = collect()
        for ((index, minute) in listOf(1, 10, 20, 30).withIndex()) {
            val suci = weak(minute, SIM_1, "suci_null_scheme", IncidentType.SIM_ID_REQUESTED)
            manager.onGroup(group(1L + index, listOf(suci), cluster = null))
        }

        val incident = store.all.single()
        assertThat(incident.foldCount).isEqualTo(4)
        assertThat(incident.startEpochMs).isEqualTo(at(1))
        assertThat(incident.endEpochMs).isEqualTo(at(30))
        assertThat(incident.verdict).isEqualTo(Verdict.INFO)
        assertThat(events.intents()).isEmpty()
    }

    @Test
    fun repeatsOfATowerLevelFindingFoldIntoOneInfoIncident() = runTest {
        for ((index, minute) in listOf(1, 12, 25).withIndex()) {
            manager.onGroup(group(1L + index, listOf(weak(minute))))
        }

        val incident = store.all.single()
        assertThat(incident.foldCount).isEqualTo(3)
    }

    @Test
    fun infoIncidentsOfAnotherTypeOrSimOrTowerDoNotFold() = runTest {
        manager.onGroup(group(1, listOf(weak(1)), cluster = null))
        manager.onGroup(group(2, listOf(weak(2, key = "other", type = IncidentType.SIM_COMMAND)), cluster = null))
        manager.onGroup(group(3, listOf(weak(3, SIM_1)), cluster = null))
        manager.onGroup(group(4, listOf(weak(4)), cluster = CLUSTER_X))

        assertThat(store.all).hasSize(4)
        assertThat(store.all.all { it.verdict == Verdict.INFO }).isTrue()
    }

    @Test
    fun anInfoIncidentDoesNotFoldAcrossMidnight() = runTest {
        // The test day starts at 22:13 UTC, so minute 100 is 23:53 and minute 120 is 00:13 the next day.
        manager.onGroup(group(1, listOf(weak(100)), cluster = null))
        manager.onGroup(group(2, listOf(weak(120)), cluster = null))

        assertThat(store.all).hasSize(2)
    }

    @Test
    fun theLocalDayFollowsTheTimeZone() = runTest {
        val east = IncidentManager(store, testSelector, testClassify, clock, zone = { ZoneOffset.ofHours(3) })
        // In UTC+3 minute 100 is 02:53 and minute 120 is 03:13, one day.
        east.onGroup(group(1, listOf(weak(100)), cluster = null))
        east.onGroup(group(2, listOf(weak(120)), cluster = null))

        assertThat(store.all.single().foldCount).isEqualTo(2)
    }

    // The status reads past a crowd of Info incidents.

    @Test
    fun theStatusStillSeesAnAlertBehindManyNewerInfoIncidents() = runTest {
        manager.onGroup(group(1, listOf(nullCipher(2))))
        for (i in 0 until 5) manager.onGroup(group(2L + i, listOf(weak(5 + i)), cluster = "lte:001-01:${300 + i}"))

        // A reader that starts after a restart sees only the store, two incidents at a time.
        clock.now = at(60)
        val reader = IncidentManager(
            store,
            testSelector,
            testClassify,
            clock,
            config = IncidentConfig(statusLookbackLimit = 2),
        )

        assertThat(reader.refreshStatus().verdict).isEqualTo(StatusVerdict.WORTH_A_LOOK)
    }

    @Test
    fun theStatusStillSeesAnAlertBehindManyMoreInfoIncidentsThanTheLookbackLimit() = runTest {
        manager.onGroup(group(1, listOf(nullCipher(2))))
        // Far more Info incidents than eight pages of the limit: an Info page can never hide the alert.
        for (i in 0 until 40) manager.onGroup(group(2L + i, listOf(weak(5 + i)), cluster = "lte:001-01:${300 + i}"))

        clock.now = at(120)
        val reader = IncidentManager(
            store,
            testSelector,
            testClassify,
            clock,
            config = IncidentConfig(statusLookbackLimit = 2),
        )

        assertThat(reader.refreshStatus().verdict).isEqualTo(StatusVerdict.WORTH_A_LOOK)
    }

    @Test
    fun theStatusReadPassesNewerAlertsWithALookbackLimitOfOne() = runTest {
        manager.onGroup(group(1, listOf(nullCipher(2), redirect(2)), cluster = "lte:001-01:300"))
        for (i in 0 until 3) manager.onGroup(group(2L + i, listOf(nullCipher(5 + i)), cluster = "lte:001-01:${400 + i}"))

        clock.now = at(60)
        val reader = IncidentManager(
            store,
            testSelector,
            testClassify,
            clock,
            config = IncidentConfig(statusLookbackLimit = 1),
        )

        // The older and worse alert is behind three newer ones. Old paging stopped after the first row.
        assertThat(reader.refreshStatus().verdict).isEqualTo(StatusVerdict.LIKELY_ATTACK)
    }

    @Test
    fun theStatusReadPassesAlertsThatShareOneStartTime() = runTest {
        manager.onGroup(group(1, listOf(nullCipher(5), redirect(5)), cluster = "lte:001-01:300"))
        for (i in 0 until 3) manager.onGroup(group(2L + i, listOf(nullCipher(5)), cluster = "lte:001-01:${400 + i}"))

        clock.now = at(60)
        val reader = IncidentManager(
            store,
            testSelector,
            testClassify,
            clock,
            config = IncidentConfig(statusLookbackLimit = 1),
        )

        // Four alerts start at the same time and the page holds one: the page widens past the tie.
        assertThat(reader.refreshStatus().verdict).isEqualTo(StatusVerdict.LIKELY_ATTACK)
    }
}
