package dev.nightjar.mast.hook.payload.ipc

import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ThreadCallRunnerTest {
    private val runner = ThreadCallRunner("test-call")

    @Test
    fun aCallReturnsItsValue() {
        assertEquals(42, runner.call(1_000) { 42 })
    }

    @Test
    fun aCallThatThrowsGivesNull() {
        assertNull(runner.call<Int>(1_000) { error("binder failure") })
        assertEquals(1, runner.call(1_000) { 1 }, "the runner works again after a failed call")
    }

    @Test
    fun aStuckCallTimesOutAndBlocksNoLaterCaller() {
        val release = CountDownLatch(1)
        val finished = CountDownLatch(1)
        val started = System.nanoTime()
        val result = runner.call(100) {
            release.await(5, TimeUnit.SECONDS)
            finished.countDown()
            1
        }
        assertNull(result)
        assertTrue(System.nanoTime() - started < TimeUnit.SECONDS.toNanos(4), "the caller waited only for the limit")

        assertNull(runner.call(1_000) { 2 }, "a new call while the stuck one runs returns null at once")

        release.countDown()
        assertTrue(finished.await(5, TimeUnit.SECONDS))
        var next: Int? = null
        repeat(50) {
            if (next == null) {
                next = runner.call(1_000) { 3 }
                if (next == null) Thread.sleep(10)
            }
        }
        assertEquals(3, next, "the runner accepts calls again once the stuck call returned")
    }

    @Test
    fun aZeroOrNegativeLimitDoesNotThrow() {
        runner.call(-5) { 1 }
        Thread.sleep(50)
        runner.call(0) { 1 }
    }
}
