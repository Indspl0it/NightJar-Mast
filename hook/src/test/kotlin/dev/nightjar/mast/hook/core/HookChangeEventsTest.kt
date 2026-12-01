package dev.nightjar.mast.hook.core

import com.google.common.truth.Truth.assertThat
import org.junit.Test

/** The change events that replace the timers of the health reporter. */
class HookChangeEventsTest {
    private val direct: (Runnable) -> Boolean = { it.run(); true }

    @Test
    fun eachReportIsAnEventForTheReporter() {
        val buffer = HookReportBuffer(capacity = 4, dispatch = direct) { }
        var events = 0
        buffer.onReport = { events++ }

        buffer.report(HookReport.Installed("a_hook", 1, 0))
        buffer.report(HookReport.Disabled("a_hook", "3 failures"))

        assertThat(events).isEqualTo(2)
    }

    @Test
    fun aListenerThatThrowsNeverLosesTheReport() {
        val buffer = HookReportBuffer(capacity = 4, dispatch = direct) { }
        buffer.onReport = { error("listener failed") }
        val report = HookReport.Installed("a_hook", 1, 0)

        buffer.report(report)

        assertThat(buffer.drain()).containsExactly(report)
    }

    @Test
    fun aSwitchThatChangesIsAnEventAndAnUnchangedSwitchIsNot() {
        val switches = HookSwitches()
        var events = 0
        switches.onChange = { events++ }

        switches.setOffIds(listOf("a_hook"))
        switches.setOffIds(listOf("a_hook"))
        switches.setAllOff(true)
        switches.setAllOff(true)
        switches.setAllOff(false)

        assertThat(events).isEqualTo(3)
        assertThat(switches.isOff("a_hook")).isTrue()
    }
}
