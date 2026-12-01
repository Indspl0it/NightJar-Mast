package dev.nightjar.mast.correlation.notify

import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.core.api.model.detection.Verdict
import dev.nightjar.mast.correlation.group.CloseReason
import dev.nightjar.mast.correlation.group.FindingGroup
import dev.nightjar.mast.correlation.incident.CLUSTER_X
import dev.nightjar.mast.correlation.incident.CLUSTER_Y
import dev.nightjar.mast.correlation.incident.IncidentEvent
import dev.nightjar.mast.correlation.incident.IncidentManager
import dev.nightjar.mast.correlation.incident.MINUTE_MS
import dev.nightjar.mast.correlation.incident.MemoryIncidentStore
import dev.nightjar.mast.correlation.incident.SIM_0
import dev.nightjar.mast.correlation.incident.SIM_1
import dev.nightjar.mast.correlation.incident.TestWallClock
import dev.nightjar.mast.correlation.incident.at
import dev.nightjar.mast.correlation.incident.group
import dev.nightjar.mast.correlation.incident.idRequest
import dev.nightjar.mast.correlation.incident.nullCipher
import dev.nightjar.mast.correlation.incident.redirect
import dev.nightjar.mast.correlation.incident.testClassify
import dev.nightjar.mast.correlation.incident.testSelector
import dev.nightjar.mast.dal.api.plugin.SimSlot
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.Test

/** Which incident changes notify, of which kind, with which content. */
@OptIn(ExperimentalCoroutinesApi::class)
class IntentPolicyTest {
    private val store = MemoryIncidentStore()
    private val manager = IncidentManager(store, testSelector, testClassify, TestWallClock())
    private val policyClock = TestWallClock(at(0))
    private val policy = IntentPolicy(policyClock)

    private lateinit var events: MutableList<IncidentEvent>
    private var seen = 0

    private fun TestScope.start() {
        events = mutableListOf()
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { manager.events().toList(events) }
    }

    /** Feeds [group] to the manager at policy time 14:[minute] and returns the new intents. */
    private suspend fun feed(group: FindingGroup, minute: Int): List<NotificationIntent> {
        policyClock.now = at(minute)
        manager.onGroup(group)
        val fresh = events.drop(seen)
        seen = events.size
        return fresh.flatMap { policy.onEvent(it) }
    }

    private fun attack(minute: Int, sim: SimSlot = SIM_0) = listOf(nullCipher(minute, sim), redirect(minute, sim))

    @Test
    fun verdictsMapToKinds() = runTest {
        start()
        assertThat(feed(group(1, attack(2)), 2).single().kind).isEqualTo(IntentKind.HEADS_UP)
        assertThat(feed(group(2, listOf(nullCipher(3)), cluster = CLUSTER_Y), 3).single().kind)
            .isEqualTo(IntentKind.SILENT)
        assertThat(feed(group(3, listOf(redirect(4)), cluster = null), 4)).isEmpty()
    }

    @Test
    fun oneHeadsUpPerSimPer30MinutesAndEachSimHasItsOwnLimit() = runTest {
        start()
        assertThat(feed(group(1, attack(2)), 2).single().kind).isEqualTo(IntentKind.HEADS_UP)

        val second = feed(group(2, attack(12), cluster = CLUSTER_Y), 12).single()
        assertThat(second.kind).isEqualTo(IntentKind.SILENT)
        assertThat(second.limited).isTrue()
        assertThat(second.verdict).isEqualTo(Verdict.LIKELY_ATTACK)

        val otherSim = feed(group(3, attack(12, SIM_1)), 12).single()
        assertThat(otherSim.kind).isEqualTo(IntentKind.HEADS_UP)
        val otherSimAgain = feed(group(4, attack(20, SIM_1), cluster = CLUSTER_Y), 20).single()
        assertThat(otherSimAgain.kind).isEqualTo(IntentKind.SILENT)

        val atTheEdge = feed(group(5, attack(32), cluster = null), 32).single()
        assertThat(atTheEdge.kind).isEqualTo(IntentKind.HEADS_UP)
    }

    @Test
    fun aFoldedRepeatGivesNoIntentButARiseDoes() = runTest {
        start()
        assertThat(feed(group(1, listOf(nullCipher(2))), 2).single().kind).isEqualTo(IntentKind.SILENT)
        assertThat(feed(group(2, listOf(nullCipher(14))), 14)).isEmpty()
        val raised = feed(group(3, listOf(nullCipher(20), idRequest(20))), 20).single()
        assertThat(raised.kind).isEqualTo(IntentKind.HEADS_UP)
        assertThat(store.all).hasSize(1)
    }

    @Test
    fun anUpdateWithoutARiseGivesNoIntent() = runTest {
        start()
        feed(group(1, attack(2)), 2)
        assertThat(feed(group(1, attack(2) + redirect(3)), 3)).isEmpty()
    }

    @Test
    fun closingANotifiedIncidentGivesBackToNormalOnce() = runTest {
        start()
        feed(group(1, attack(2)), 2)
        val closed = feed(group(1, attack(2), closed = CloseReason.IDLE), 20)
        assertThat(closed.single().kind).isEqualTo(IntentKind.BACK_TO_NORMAL)
        assertThat(closed.single().sim).isEqualTo(SIM_0)

        // A silent fold reopens and closes it again: nothing more to announce.
        feed(group(2, attack(25)), 25)
        assertThat(feed(group(2, attack(25), closed = CloseReason.IDLE), 45)).isEmpty()
    }

    @Test
    fun closingAnInfoIncidentGivesNothing() = runTest {
        start()
        feed(group(1, listOf(redirect(2))), 2)
        assertThat(feed(group(1, listOf(redirect(2)), closed = CloseReason.IDLE), 20)).isEmpty()
    }

    @Test
    fun everyIntentCarriesTheSimTowerTitleAndOneAction() = runTest {
        start()
        val intent = feed(group(1, attack(2)), 2).single()
        val card = requireNotNull(testSelector.card("forced-onto-2g"))
        assertThat(intent.simLabel).isEqualTo("sim_1")
        assertThat(intent.towerKey).isEqualTo(TowerDescriber.KNOWN_KEY)
        assertThat(intent.clusterKey).isEqualTo(CLUSTER_X)
        assertThat(intent.titleKey).isEqualTo(card.titleKey)
        assertThat(intent.action).isEqualTo(card.defaultAction)
        assertThat(intent.atMs).isEqualTo(at(2))

        val unknownTower = feed(group(2, listOf(nullCipher(5, SIM_1)), cluster = null), 5).single()
        assertThat(unknownTower.simLabel).isEqualTo("sim_2")
        assertThat(unknownTower.towerKey).isEqualTo(TowerDescriber.UNKNOWN_KEY)
        assertThat(unknownTower.titleKey).isEqualTo(testSelector.card("encryption-switched-off")?.titleKey)
    }

    @Test
    fun customLabelsAndTowerKeysAreUsed() {
        val labels = SimLabels { "label_${it.index}" }
        val towers = TowerDescriber { "tower_$it" }
        assertThat(labels.labelOf(SIM_1)).isEqualTo("label_1")
        assertThat(towers.describe(CLUSTER_X)).isEqualTo("tower_$CLUSTER_X")
        assertThat(SimLabels.DEFAULT.labelOf(SimSlot.DEVICE)).isEqualTo("device")
        assertThat(IntentPolicy.HEADS_UP_WINDOW_MS).isEqualTo(30 * MINUTE_MS)
    }
}
