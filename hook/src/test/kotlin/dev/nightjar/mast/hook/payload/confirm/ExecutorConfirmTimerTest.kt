package dev.nightjar.mast.hook.payload.confirm

import com.google.common.truth.Truth.assertThat
import org.junit.After
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

class ExecutorConfirmTimerTest {
    private val executor = ScheduledThreadPoolExecutor(1)
    private val timer = ExecutorConfirmTimer(executor)

    @After
    fun stop() {
        executor.shutdownNow()
    }

    @Test
    fun scheduledTaskRuns() {
        val ran = CountDownLatch(1)

        assertThat(timer.schedule(1) { ran.countDown() }).isNotNull()

        assertThat(ran.await(5, TimeUnit.SECONDS)).isTrue()
    }

    @Test
    fun cancelledTaskDoesNotRun() {
        val runs = AtomicInteger()
        val cancel = timer.schedule(200) { runs.incrementAndGet() }

        cancel?.cancel()
        val after = CountDownLatch(1)
        timer.schedule(400) { after.countDown() }

        assertThat(after.await(5, TimeUnit.SECONDS)).isTrue()
        assertThat(runs.get()).isEqualTo(0)
    }

    @Test
    fun throwingTaskKeepsTheThreadAlive() {
        timer.schedule(1) { error("task failure") }
        val next = CountDownLatch(1)
        timer.schedule(50) { next.countDown() }

        assertThat(next.await(5, TimeUnit.SECONDS)).isTrue()
    }

    @Test
    fun stoppedExecutorGivesNull() {
        executor.shutdownNow()

        assertThat(timer.schedule(1) {}).isNull()
    }
}
