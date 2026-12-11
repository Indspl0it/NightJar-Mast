package dev.nightjar.mast.app.wiring.recorder

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class SequentialStoreQueueTest {

    @Test
    fun aTimeoutInsideOneWriteIsAFailureAndTheNextWriteStillRuns() = runTest {
        val queue = SequentialStoreQueue(backgroundScope) {}
        val ran = mutableListOf<Int>()

        queue.offer(1L) { withTimeout(10) { delay(1_000) } }
        queue.offer(2L) { throw CancellationException("cancelled inside the write") }
        queue.offer(3L) { ran += 3 }
        testScheduler.advanceTimeBy(100)
        runCurrent()

        assertEquals(listOf(3), ran)
        assertEquals(2L, queue.failures)
        assertEquals(1L, queue.completed)
    }

    @Test
    fun theEndOfTheQueueScopeStopsTheQueue() = runTest {
        val scope = CoroutineScope(StandardTestDispatcher(testScheduler) + Job())
        val queue = SequentialStoreQueue(scope) {}
        runCurrent()
        scope.cancel()
        runCurrent()

        queue.offer(1L) {}
        runCurrent()
        assertEquals(0L, queue.completed)
        assertTrue(queue.failures == 0L)
    }

    @Test
    fun aFullQueueCountsTheDrop() = runTest {
        val drops = mutableListOf<Long>()
        val queue = SequentialStoreQueue(backgroundScope, capacity = 1) { drops += it }
        // The writer coroutine has not run yet, so the first write fills the queue.
        assertTrue(queue.offer(1L) {})
        assertFalse(queue.offer(2L) {})
        assertEquals(listOf(2L), drops)
        assertEquals(1L, queue.drops)
    }
}
