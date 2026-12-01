package dev.nightjar.mast.correlation.incident

import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.correlation.group.CloseReason
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.Test

/** An incident that keeps folding keeps a bounded memory and the same verdict. */
@OptIn(ExperimentalCoroutinesApi::class)
class IncidentMemoryTest {
    private val store = MemoryIncidentStore()
    private val clock = TestWallClock()

    @Test
    fun anIncidentThatKeepsFoldingKeepsABoundedNumberOfGroupEntries() = runTest {
        val manager = IncidentManager(store, testSelector, testClassify, clock)
        manager.onGroup(group(1, listOf(nullCipher(0)), closed = CloseReason.IDLE))
        val first = store.all.single()

        // A repeat every 20 minutes for about 13 hours, each in its own closed group.
        for (i in 1..40) {
            manager.onGroup(group(1L + i, listOf(nullCipher(i * 20)), closed = CloseReason.IDLE))
        }

        val incident = store.all.single()
        assertThat(incident.foldCount).isEqualTo(41)
        assertThat(incident.verdict).isEqualTo(first.verdict)
        // Before the fix one entry per folded group was kept: 41.
        assertThat(manager.groupEntryCount(incident.id)).isAtMost(17)
    }

    @Test
    fun theMergedEntryKeepsTheStrongestSignalOfEachKey() = runTest {
        val manager = IncidentManager(store, testSelector, testClassify, clock)
        val events = mutableListOf<IncidentEvent>()
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { manager.events().toList(events) }
        // A strong and a medium signal, then many closed repeats of the medium one only.
        manager.onGroup(group(1, listOf(nullCipher(0), redirect(0)), closed = CloseReason.IDLE))
        for (i in 1..20) {
            manager.onGroup(group(1L + i, listOf(redirect(i * 20)), closed = CloseReason.IDLE))
        }
        // The strong signal of the first group is still counted after the merge, once.
        val counted = events.last().result.counted.map { it.key }
        assertThat(counted).containsExactly("null_cipher", "redirect_2g")
        assertThat(manager.groupEntryCount(store.all.single().id)).isAtMost(17)
    }
}
