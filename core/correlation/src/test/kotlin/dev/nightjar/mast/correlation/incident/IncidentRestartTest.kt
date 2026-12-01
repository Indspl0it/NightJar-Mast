package dev.nightjar.mast.correlation.incident

import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.core.api.read.IncidentChange
import kotlinx.coroutines.test.runTest
import org.junit.Test

/** An incident that was open when the process stopped is closed at the next start. */
class IncidentRestartTest {
    private val store = MemoryIncidentStore()
    private val clock = TestWallClock()

    @Test
    fun aStoredOpenIncidentWithNoGroupIsClosedAtStart() = runTest {
        val before = IncidentManager(store, testSelector, testClassify, clock)
        before.onGroup(group(1, listOf(nullCipher(2), redirect(2))))
        val stored = store.all.single()
        assertThat(stored.open).isTrue()

        // The process restarts: a new manager over the same store.
        clock.now = at(10)
        val after = IncidentManager(store, testSelector, testClassify, clock)
        val updates = after.closeOrphans()

        val closed = store.all.single()
        assertThat(closed.open).isFalse()
        assertThat(closed.endEpochMs).isEqualTo(stored.endEpochMs)
        assertThat(closed.verdict).isEqualTo(stored.verdict)
        assertThat(updates.single().change).isEqualTo(IncidentChange.CLOSED)
        assertThat(updates.single().previousVerdict).isEqualTo(stored.verdict)
    }

    @Test
    fun anIncidentThatTheManagerTracksStaysOpen() = runTest {
        val manager = IncidentManager(store, testSelector, testClassify, clock)
        manager.onGroup(group(1, listOf(nullCipher(2))))
        assertThat(manager.closeOrphans()).isEmpty()
        assertThat(store.all.single().open).isTrue()
    }

    @Test
    fun aSecondCallFindsNothingToClose() = runTest {
        IncidentManager(store, testSelector, testClassify, clock).onGroup(group(1, listOf(nullCipher(2))))
        val after = IncidentManager(store, testSelector, testClassify, clock)
        assertThat(after.closeOrphans()).hasSize(1)
        assertThat(after.closeOrphans()).isEmpty()
    }
}
