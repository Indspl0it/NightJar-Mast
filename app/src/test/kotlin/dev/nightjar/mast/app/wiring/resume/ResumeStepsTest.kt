package dev.nightjar.mast.app.wiring.resume

import com.google.common.truth.Truth.assertThat
import kotlinx.coroutines.test.runTest
import org.junit.Test

class ResumeStepsTest {
    @Test
    fun aFailedStepDoesNotStopTheNextOnesAndRunsAgainAtTheNextEvent() = runTest {
        val calls = mutableListOf<String>()
        val warnings = mutableListOf<String>()
        var fail = true
        val steps = ResumeSteps.build(warn = { text, _ -> warnings += text }) {
            step("a") { calls += "a" }
            step("b") {
                calls += "b"
                if (fail) error("store closed")
            }
            step("c") { calls += "c" }
        }

        steps.run()
        assertThat(calls).containsExactly("a", "b", "c").inOrder()
        assertThat(warnings).hasSize(1)

        fail = false
        steps.run()
        assertThat(calls).hasSize(6)
        assertThat(warnings).hasSize(1)
    }
}
