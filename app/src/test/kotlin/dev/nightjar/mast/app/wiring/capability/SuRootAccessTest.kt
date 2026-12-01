package dev.nightjar.mast.app.wiring.capability

import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.backend.bridgeclient.health.RootCheck
import dev.nightjar.mast.bridge.launcher.BridgeLauncher
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.Test

class SuRootAccessTest {
    private class FakeShell(private val result: () -> BridgeLauncher.ShellResult) : BridgeLauncher.RootShell {
        val scripts = ArrayList<String>()

        override fun run(script: String, timeoutMs: Long): BridgeLauncher.ShellResult {
            scripts += script
            return result()
        }
    }

    private suspend fun checkWith(shell: FakeShell, dispatcher: TestDispatcher): RootCheck =
        SuRootAccess(shell, dispatcher).check()

    @Test
    fun `uid 0 is granted and only the fixed script runs`() = runTest {
        val shell = FakeShell { BridgeLauncher.ShellResult(0, "0\n") }
        assertThat(checkWith(shell, StandardTestDispatcher(testScheduler))).isEqualTo(RootCheck.GRANTED)
        assertThat(shell.scripts).containsExactly(SuRootAccess.SCRIPT_ID)
    }

    @Test
    fun `a refused or non-root shell is denied`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        assertThat(checkWith(FakeShell { BridgeLauncher.ShellResult(1, "") }, dispatcher)).isEqualTo(RootCheck.DENIED)
        assertThat(checkWith(FakeShell { BridgeLauncher.ShellResult(0, "2000\n") }, dispatcher)).isEqualTo(RootCheck.DENIED)
        assertThat(checkWith(FakeShell { BridgeLauncher.ShellResult(0, "") }, dispatcher)).isEqualTo(RootCheck.DENIED)
    }

    @Test
    fun `a shell that did not start or end is unknown, never granted`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        assertThat(checkWith(FakeShell { BridgeLauncher.ShellResult(-1, "0") }, dispatcher)).isEqualTo(RootCheck.UNKNOWN)
    }

    @Test
    fun `a shell that throws is unknown`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        assertThat(checkWith(FakeShell { throw IllegalStateException("broken") }, dispatcher)).isEqualTo(RootCheck.UNKNOWN)
    }

    @Test
    fun `a timeout that is not positive is refused`() {
        val failure = runCatching { SuRootAccess(FakeShell { BridgeLauncher.ShellResult(0, "0") }, StandardTestDispatcher(), 0L) }
            .exceptionOrNull()
        assertThat(failure).isInstanceOf(IllegalArgumentException::class.java)
    }
}
