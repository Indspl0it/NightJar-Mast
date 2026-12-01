package dev.nightjar.mast.hook.core

import com.google.common.truth.Truth.assertThat
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import org.junit.Test

/** The first failure of one hook switches that hook off for the process lifetime. */
class SelfDisableTest {

    private val h = Harness()
    private var runs = 0

    private fun hookThatAlwaysFails(id: String = "flaky") =
        h.hookDial(id, callback(onBefore = { runs++; throw IllegalStateException() }))

    @Test
    fun theFirstFailureDisablesTheHook() {
        hookThatAlwaysFails()

        h.dial("1")

        val state = h.runtime.stateOf("flaky")!!
        assertThat(state.disabled).isTrue()
        val disabled = h.reporter.of<HookReport.Disabled>().single()
        assertThat(disabled.hookId).isEqualTo("flaky")
        assertThat(disabled.reason).isEqualTo("failed: IllegalStateException")
        assertThat(h.reporter.of<HookReport.Failed>().map { it.failures }).containsExactly(1)
    }

    @Test
    fun disabledHookIsPassThroughForTheRestOfTheProcess() {
        hookThatAlwaysFails()
        h.dial("1")

        h.clock.advanceMinutes(60 * 24)
        repeat(5) { assertThat(h.dial("123")).isEqualTo(3) }

        assertThat(runs).isEqualTo(1)
        assertThat(h.reporter.of<HookReport.Disabled>()).hasSize(1)
        assertThat(h.runtime.stateOf("flaky")!!.disabled).isTrue()
    }

    @Test
    fun oneHookDisablingLeavesOtherHooksRunning() {
        var otherRuns = 0
        h.start(
            TestPlugin("flaky", onInstall = { _, sink ->
                sink.safeHook(DIAL, callback(onBefore = { throw IllegalStateException() }))
            }),
            TestPlugin("steady", onInstall = { _, sink ->
                sink.safeHook(DIAL, callback(onBefore = { otherRuns++ }))
            }),
        )

        h.dial("1")
        h.dial("1")

        assertThat(h.runtime.stateOf("flaky")!!.disabled).isTrue()
        assertThat(h.runtime.stateOf("steady")!!.disabled).isFalse()
        assertThat(otherRuns).isEqualTo(2)
    }

    @Test
    fun concurrentFailuresDisableExactlyOnce() {
        hookThatAlwaysFails()
        val threads = 8
        val pool = Executors.newFixedThreadPool(threads)
        val go = CountDownLatch(1)
        try {
            val done = CountDownLatch(threads)
            repeat(threads) {
                pool.execute {
                    go.await()
                    repeat(10) { h.dial("1") }
                    done.countDown()
                }
            }
            go.countDown()
            assertThat(done.await(10, TimeUnit.SECONDS)).isTrue()
        } finally {
            pool.shutdownNow()
        }

        assertThat(h.reporter.of<HookReport.Disabled>()).hasSize(1)
        assertThat(h.runtime.stateOf("flaky")!!.disabled).isTrue()
    }

    @Test
    fun anInstallFailureDisablesTheHook() {
        val h2 = Harness()
        h2.start(
            TestPlugin("fails_everywhere", onInstall = { _, sink ->
                sink.safeHook(DIAL, callback(onBefore = { throw IllegalStateException() }))
                throw IllegalStateException("install bug")
            }),
        )

        assertThat(h2.runtime.stateOf("fails_everywhere")!!.disabled).isTrue()
    }
}
