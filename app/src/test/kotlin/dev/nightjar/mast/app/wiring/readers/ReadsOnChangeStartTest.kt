package dev.nightjar.mast.app.wiring.readers

import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.app.wiring.readmodels.readsOnChange
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Test
import java.util.concurrent.atomic.AtomicInteger
import kotlin.coroutines.EmptyCoroutineContext

/**
 * The first read of a reader comes from the table observer. The resume signal is a state flow that
 * gives its current value at once, so the wiring skips that value with `drop(1)`; a reader then
 * reads once at start, and once more for each resume.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class ReadsOnChangeStartTest {

    @Test
    fun aResumeSignalThatSkipsItsCurrentValueReadsOnceAtStartAndOnceForEachResume() = runTest {
        val generation = MutableStateFlow(0L)
        val reads = AtomicInteger()
        val changes = TestTableChanges()
        val flow = changes.readsOnChange(
            tables = setOf("incidents"),
            alsoOn = generation.drop(1).map { },
            context = EmptyCoroutineContext,
        ) { reads.incrementAndGet() }
        val seen = ArrayList<Int>()
        backgroundScope.launch { flow.collect { seen += it } }

        runCurrent()
        assertThat(reads.get()).isEqualTo(1)
        assertThat(seen).containsExactly(1)

        generation.value = 1L
        runCurrent()
        assertThat(reads.get()).isEqualTo(2)

        changes.changed("incidents")
        runCurrent()
        assertThat(reads.get()).isEqualTo(3)
        assertThat(seen).containsExactly(1, 2, 3).inOrder()
    }

    @Test
    fun aFailedFirstReadWithoutAFallbackEmitsNothingAndTheNextChangeReadsAgain() = runTest {
        val changes = TestTableChanges()
        val attempts = AtomicInteger()
        val flow = changes.readsOnChange(tables = setOf("incidents")) {
            if (attempts.incrementAndGet() == 1) error("store closed") else attempts.get()
        }
        val seen = ArrayList<Int>()
        backgroundScope.launch { flow.collect { seen += it } }

        runCurrent()
        assertThat(seen).isEmpty()

        changes.changed("incidents")
        runCurrent()
        assertThat(seen).containsExactly(2)
    }

    @Test
    fun aFailedFirstReadWithAFallbackEmitsTheFallbackOnceAndALaterFailureKeepsTheLastResult() = runTest {
        val changes = TestTableChanges()
        val attempts = AtomicInteger()
        val flow = changes.readsOnChange(
            tables = setOf("incidents"),
            onFirstFailure = { -1 },
        ) {
            when (attempts.incrementAndGet()) {
                1 -> error("store closed")
                2 -> 20
                else -> error("store closed again")
            }
        }
        val seen = ArrayList<Int>()
        backgroundScope.launch { flow.collect { seen += it } }

        runCurrent()
        assertThat(seen).containsExactly(-1)

        changes.changed("incidents")
        runCurrent()
        changes.changed("incidents")
        runCurrent()

        assertThat(seen).containsExactly(-1, 20).inOrder()
    }
}
