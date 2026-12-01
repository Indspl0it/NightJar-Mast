package dev.nightjar.mast.app.wiring.module

import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.bridge.launcher.BridgeLauncher
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class RootPhoneRebootTest {

    private class TestShell(private val result: () -> BridgeLauncher.ShellResult) : BridgeLauncher.RootShell {
        val scripts = mutableListOf<String>()

        override fun run(script: String, timeoutMs: Long): BridgeLauncher.ShellResult {
            scripts += script
            return result()
        }
    }

    @Test
    fun theRestartRunsTheFixedCommandAtOnce() = runTest {
        val shell = TestShell { BridgeLauncher.ShellResult(0, "") }

        val outcome = RootPhoneReboot(shell, StandardTestDispatcher(testScheduler)).reboot()

        assertThat(outcome).isEqualTo(RebootOutcome.STARTED)
        assertThat(shell.scripts).containsExactly(RootPhoneReboot.SCRIPT)
        assertThat(testScheduler.currentTime).isEqualTo(0L)
    }

    @Test
    fun aFailedOrThrowingShellIsAFailure() = runTest {
        val failing = TestShell { BridgeLauncher.ShellResult(1, "not allowed") }
        assertThat(RootPhoneReboot(failing, StandardTestDispatcher(testScheduler)).reboot())
            .isEqualTo(RebootOutcome.FAILED)

        val throwing = TestShell { throw IllegalStateException("no su") }
        assertThat(RootPhoneReboot(throwing, StandardTestDispatcher(testScheduler)).reboot())
            .isEqualTo(RebootOutcome.FAILED)
    }

    @Test
    fun aSecondRequestWhileOneRunsIsAlreadyRunning() = runTest(UnconfinedTestDispatcher()) {
        val reboot = RootPhoneReboot(
            TestShell { BridgeLauncher.ShellResult(0, "") },
            StandardTestDispatcher(testScheduler),
        )

        val first = async { reboot.reboot() }
        assertThat(reboot.reboot()).isEqualTo(RebootOutcome.ALREADY_RUNNING)

        assertThat(first.await()).isEqualTo(RebootOutcome.STARTED)
    }
}
