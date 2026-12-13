package dev.nightjar.mast.app.wiring.power

import com.google.common.truth.Truth.assertThat
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class StallReassertTest {

    @Test
    fun eachNewStallRunsTheExemptionOnce() = runTest {
        val stalls = MutableStateFlow(0L)
        var runs = 0
        val results = mutableListOf<String>()
        val watcher = launch {
            StallReassert(stalls) {
                runs++
                "reasserted"
            }.watch { results += it }
        }
        runCurrent()
        // No stall since app start: nothing runs.
        assertThat(runs).isEqualTo(0)

        stalls.value = 1L
        runCurrent()
        assertThat(runs).isEqualTo(1)

        stalls.value = 2L
        runCurrent()
        assertThat(runs).isEqualTo(2)
        assertThat(results).containsExactly("reasserted", "reasserted").inOrder()
        watcher.cancel()
    }

    @Test
    fun aStallThatComesDuringARunIsHandledAfterIt() = runTest {
        val stalls = MutableStateFlow(0L)
        val gate = CompletableDeferred<Unit>()
        var runs = 0
        val watcher = launch {
            StallReassert(stalls) {
                runs++
                if (runs == 1) gate.await()
                "set"
            }.watch { }
        }
        stalls.value = 1L
        runCurrent()
        assertThat(runs).isEqualTo(1)
        stalls.value = 2L
        runCurrent()
        // The first run still waits: the second stall has not started a run of its own yet.
        assertThat(runs).isEqualTo(1)

        gate.complete(Unit)
        runCurrent()
        assertThat(runs).isEqualTo(2)
        watcher.cancel()
    }

    @Test
    fun theResultNamesEachStepOrTheMissingRoot() {
        val names = listOf("oplus_freezer")
        assertThat(StallReassert.resultOf(names, mapOf("oplus_freezer" to "reasserted", "aosp_idle" to "kept")))
            .isEqualTo("reasserted")
        assertThat(StallReassert.resultOf(names, mapOf("root" to "no"))).isEqualTo(StallReassert.NO_ROOT)
        assertThat(StallReassert.resultOf(names, mapOf("aosp_idle" to "kept"))).isEqualTo(StallReassert.NONE)
        assertThat(StallReassert.resultOf(listOf("a", "b"), mapOf("a" to "set", "b" to "failed"))).isEqualTo("set,failed")
    }
}
