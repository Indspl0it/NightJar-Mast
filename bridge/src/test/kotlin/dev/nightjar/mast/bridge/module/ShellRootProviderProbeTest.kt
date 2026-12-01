package dev.nightjar.mast.bridge.module

import dev.nightjar.mast.bridge.launcher.BridgeLauncher
import dev.nightjar.mast.bridge.launcher.BridgeLauncher.ShellResult
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue
import org.junit.Test

class ShellRootProviderProbeTest {
    private class FakeShell(var result: ShellResult) : BridgeLauncher.RootShell {
        val scripts = mutableListOf<String>()

        override fun run(script: String, timeoutMs: Long): ShellResult {
            scripts += script
            return result
        }
    }

    private fun detect(result: ShellResult): RootProviderKind? = ShellRootProviderProbe(FakeShell(result)).detect()

    @Test
    fun theNamePrintedByTheScriptGivesTheProvider() {
        assertEquals(RootProviderKind.KERNEL_SU, detect(ShellResult(0, "ksud\n")))
        assertEquals(RootProviderKind.APATCH, detect(ShellResult(0, "apd\n")))
        assertEquals(RootProviderKind.MAGISK, detect(ShellResult(0, "magisk\n")))
    }

    @Test
    fun noManagerOrNoRootOrOtherOutputGivesNull() {
        assertNull(detect(ShellResult(ShellModuleBridge.EXIT_NO_MANAGER, "")))
        assertNull(detect(ShellResult(-1, "")))
        assertNull(detect(ShellResult(0, "something else\n")))
        assertNull(detect(ShellResult(0, "")))
    }

    @Test
    fun theScriptIsFixedAndOnlyReads() {
        val shell = FakeShell(ShellResult(0, "magisk\n"))
        ShellRootProviderProbe(shell).detect()
        val script = shell.scripts.single()
        assertTrue(script.contains("MGR=ksud"))
        assertTrue(script.contains("echo \"\$MGR\""))
        assertTrue(!script.contains("install"))
    }
}
