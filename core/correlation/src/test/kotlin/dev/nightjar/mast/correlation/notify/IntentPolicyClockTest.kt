package dev.nightjar.mast.correlation.notify

import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.correlation.incident.CLUSTER_Y
import dev.nightjar.mast.correlation.incident.IncidentEvent
import dev.nightjar.mast.correlation.incident.IncidentManager
import dev.nightjar.mast.correlation.incident.MemoryIncidentStore
import dev.nightjar.mast.correlation.incident.TestWallClock
import dev.nightjar.mast.correlation.incident.at
import dev.nightjar.mast.correlation.incident.group
import dev.nightjar.mast.correlation.incident.nullCipher
import dev.nightjar.mast.correlation.incident.redirect
import dev.nightjar.mast.correlation.incident.testClassify
import dev.nightjar.mast.correlation.incident.testSelector
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.Test

/** The heads-up limit holds when the wall clock jumps back. */
@OptIn(ExperimentalCoroutinesApi::class)
class IntentPolicyClockTest {
    private val store = MemoryIncidentStore()
    private val manager = IncidentManager(store, testSelector, testClassify, TestWallClock())
    private val wall = TestWallClock(at(0))
    private var elapsedMs = 0L

    @Test
    fun aWallClockJumpBackDoesNotOpenANewHeadsUp() = runTest {
        val events = mutableListOf<IncidentEvent>()
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { manager.events().toList(events) }
        val policy = IntentPolicy(wall, limitClock = { elapsedMs })

        manager.onGroup(group(1, listOf(nullCipher(2), redirect(2))))
        val first = events.flatMap { policy.onEvent(it) }
        assertThat(first.single().kind).isEqualTo(IntentKind.HEADS_UP)

        // A network time update moves the wall clock back one hour; 5 minutes pass on the
        // monotonic clock. A second Threat on the same SIM must stay silent.
        wall.now = at(0) - 60 * 60_000L
        elapsedMs += 5 * 60_000L
        val before = events.size
        manager.onGroup(group(2, listOf(nullCipher(7), redirect(7)), cluster = CLUSTER_Y))
        val second = events.drop(before).flatMap { policy.onEvent(it) }
        assertThat(second.single().kind).isEqualTo(IntentKind.SILENT)
        assertThat(second.single().limited).isTrue()
    }

    @Test
    fun withOnlyTheWallClockAJumpBackStillKeepsTheLimit() = runTest {
        val events = mutableListOf<IncidentEvent>()
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { manager.events().toList(events) }
        val policy = IntentPolicy(wall)

        manager.onGroup(group(1, listOf(nullCipher(2), redirect(2))))
        assertThat(events.flatMap { policy.onEvent(it) }.single().kind).isEqualTo(IntentKind.HEADS_UP)

        wall.now = at(0) - 60 * 60_000L
        val before = events.size
        manager.onGroup(group(2, listOf(nullCipher(7), redirect(7)), cluster = CLUSTER_Y))
        assertThat(events.drop(before).flatMap { policy.onEvent(it) }.single().kind).isEqualTo(IntentKind.SILENT)
    }
}
