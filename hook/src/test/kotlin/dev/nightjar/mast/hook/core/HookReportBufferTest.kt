package dev.nightjar.mast.hook.core

import com.google.common.truth.Truth.assertThat
import org.junit.Assert.assertThrows
import org.junit.Test

class HookReportBufferTest {

    private val logs = mutableListOf<String>()

    /** Runs the log task at once, so tests see the log line without waiting for a thread. */
    private val direct: (Runnable) -> Boolean = { it.run(); true }

    @Test
    fun logLinesAreWrittenByTheDispatcherNotTheCaller() {
        val queued = mutableListOf<Runnable>()
        val buffer = HookReportBuffer(capacity = 4, dispatch = { queued += it; true }) { logs += it }

        buffer.report(HookReport.Disabled("a_hook", "3 failures"))

        assertThat(logs).isEmpty()
        queued.single().run()
        assertThat(logs).containsExactly("NightJar hook: Disabled(hookId=a_hook, reason=3 failures)")
    }

    @Test
    fun rejectedOrFailingDispatchKeepsTheReportAndCountsTheLostLog() {
        val rejecting = HookReportBuffer(capacity = 4, dispatch = { false }) { logs += it }
        val throwing = HookReportBuffer(capacity = 4, dispatch = { throw IllegalStateException() }) { logs += it }
        val report = HookReport.Skipped("a_hook", "invalid id")

        rejecting.report(report)
        throwing.report(report)

        assertThat(rejecting.drain()).containsExactly(report)
        assertThat(throwing.drain()).containsExactly(report)
        assertThat(rejecting.droppedLogCount).isEqualTo(1)
        assertThat(throwing.droppedLogCount).isEqualTo(1)
        assertThat(logs).isEmpty()
    }

    @Test
    fun keepsReportsInOrderUntilDrained() {
        val buffer = HookReportBuffer(capacity = 4, dispatch = direct) { logs += it }
        val first = HookReport.Skipped("a_hook", "invalid id")
        val second = HookReport.Disabled("b_hook", "3 failures")

        buffer.report(first)
        buffer.report(second)

        assertThat(buffer.drain()).containsExactly(first, second).inOrder()
        assertThat(buffer.drain()).isEmpty()
        assertThat(logs).hasSize(2)
    }

    @Test
    fun fullBufferDropsTheOldestAndCountsIt() {
        val buffer = HookReportBuffer(capacity = 2, dispatch = direct) { }
        val reports = (1..3).map { HookReport.Skipped("hook_$it", "invalid id") }

        reports.forEach(buffer::report)

        assertThat(buffer.drain()).containsExactly(reports[1], reports[2]).inOrder()
        assertThat(buffer.droppedCount).isEqualTo(1)
    }

    @Test
    fun failingLogDoesNotLoseTheReport() {
        val buffer = HookReportBuffer(capacity = 2, dispatch = direct) { throw IllegalStateException() }
        val report = HookReport.Skipped("a_hook", "invalid id")

        buffer.report(report)

        assertThat(buffer.drain()).containsExactly(report)
    }

    @Test
    fun capacityMustBePositive() {
        assertThrows(IllegalArgumentException::class.java) { HookReportBuffer(capacity = 0, dispatch = direct) { } }
    }
}
