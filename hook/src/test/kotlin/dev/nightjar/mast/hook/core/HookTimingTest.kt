package dev.nightjar.mast.hook.core

import com.google.common.truth.Truth.assertThat
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import org.junit.Test

/** Callbacks stay cheap on the hooked thread; heavier work runs on the hook's own thread. */
class HookTimingTest {

    private val h = Harness()

    @Test
    fun wrapperAddsAtMostOneMillisecondAtP99() {
        var copied: Any? = null
        h.hookDial("field_copy", callback(onBefore = { copied = it.arg(0) }, onAfter = { copied = it.result }))
        val frameArgs = arrayOf<Any?>("12345")
        val warmup = 20_000
        val measured = 20_000
        repeat(warmup) { h.backend.invoke(DIAL, h.telephony, frameArgs) { 0 } }

        val samples = LongArray(measured)
        for (i in 0 until measured) {
            val start = System.nanoTime()
            h.backend.invoke(DIAL, h.telephony, frameArgs) { 0 }
            samples[i] = System.nanoTime() - start
        }
        samples.sort()
        val p99 = samples[(measured * 99) / 100]

        assertThat(copied).isNotNull()
        assertThat(p99).isAtMost(1_000_000L)
    }

    @Test
    fun backgroundWorkRunsOnTheHooksOwnSingleThreadInOrder() {
        val threads = CopyOnWriteArrayList<String>()
        val order = CopyOnWriteArrayList<Int>()
        val done = CountDownLatch(20)
        var sink: HookSink? = null
        h.start(TestPlugin("bg_hook", onInstall = { _, s -> sink = s }))
        val callerThread = Thread.currentThread().name

        repeat(20) { i ->
            assertThat(
                sink!!.background {
                    threads += Thread.currentThread().name
                    order += i
                    done.countDown()
                },
            ).isTrue()
        }

        assertThat(done.await(5, TimeUnit.SECONDS)).isTrue()
        assertThat(threads.toSet()).containsExactly("nj-hook-bg_hook")
        assertThat(threads).doesNotContain(callerThread)
        assertThat(order).isEqualTo((0 until 20).toList())
    }

    @Test
    fun backgroundFailureIsCountedAndReported() {
        val done = CountDownLatch(1)
        var sink: HookSink? = null
        h.start(TestPlugin("bg_fail", onInstall = { _, s -> sink = s }))

        sink!!.background {
            try {
                throw IllegalStateException()
            } finally {
                done.countDown()
            }
        }

        assertThat(done.await(5, TimeUnit.SECONDS)).isTrue()
        awaitCondition { h.reporter.of<HookReport.Failed>().isNotEmpty() }
        assertThat(h.reporter.of<HookReport.Failed>().single())
            .isEqualTo(HookReport.Failed("bg_fail", "background", "IllegalStateException", 1))
    }

    @Test
    fun fullQueueDropsWorkWithoutBlockingTheCaller() {
        val release = CountDownLatch(1)
        val started = CountDownLatch(1)
        var sink: HookSink? = null
        h.start(TestPlugin("bg_full", onInstall = { _, s -> sink = s }))
        try {
            sink!!.background {
                started.countDown()
                release.await(10, TimeUnit.SECONDS)
            }
            assertThat(started.await(5, TimeUnit.SECONDS)).isTrue()
            repeat(BackgroundRunner.DEFAULT_QUEUE_CAPACITY) { assertThat(sink!!.background {}).isTrue() }

            val begin = System.nanoTime()
            val accepted = sink!!.background {}
            val elapsed = System.nanoTime() - begin

            assertThat(accepted).isFalse()
            assertThat(elapsed).isLessThan(TimeUnit.MILLISECONDS.toNanos(50))
            assertThat(h.runtime.stateOf("bg_full")!!.droppedBackgroundCount).isEqualTo(1)

            repeat(4) { assertThat(sink!!.background {}).isFalse() }

            assertThat(h.runtime.stateOf("bg_full")!!.droppedBackgroundCount).isEqualTo(5)
            assertThat(h.reporter.of<HookReport.BackgroundDropped>().map { it.dropped })
                .containsExactly(1L, 2L, 4L).inOrder()
        } finally {
            release.countDown()
        }
    }

    @Test
    fun switchedOffHookRunsNoBackgroundWork() {
        var sink: HookSink? = null
        h.start(TestPlugin("bg_off", onInstall = { _, s -> sink = s }))
        h.runtime.switches.setOffIds(listOf("bg_off"))

        assertThat(sink!!.background {}).isFalse()
    }

    @Test
    fun queuedWorkIsSkippedWhenTheHookIsSwitchedOffBeforeItRuns() {
        val release = CountDownLatch(1)
        val started = CountDownLatch(1)
        val ranLate = AtomicBoolean(false)
        var sink: HookSink? = null
        h.start(TestPlugin("bg_late", onInstall = { _, s -> sink = s }))
        sink!!.background {
            started.countDown()
            release.await(10, TimeUnit.SECONDS)
        }
        assertThat(started.await(5, TimeUnit.SECONDS)).isTrue()
        val done = CountDownLatch(1)
        sink!!.background { ranLate.set(true) }
        sink!!.background { done.countDown() }

        h.runtime.switches.setAllOff(true)
        release.countDown()
        Thread.sleep(200)
        h.runtime.switches.setAllOff(false)

        assertThat(ranLate.get()).isFalse()
        assertThat(done.count).isEqualTo(1)
    }

    private fun awaitCondition(condition: () -> Boolean) {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
        while (!condition() && System.nanoTime() < deadline) Thread.sleep(5)
    }
}
