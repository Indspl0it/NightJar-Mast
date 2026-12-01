package dev.nightjar.mast.bridge.module

import dev.nightjar.mast.bridge.launcher.BridgeLauncher
import dev.nightjar.mast.bridge.launcher.BridgeLauncher.ShellResult
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import org.junit.Test

class ShellModuleBridgeTest {

    private class FakeShell(var result: ShellResult = ShellResult(0, "")) : BridgeLauncher.RootShell {
        val scripts = mutableListOf<String>()
        val timeouts = mutableListOf<Long>()

        override fun run(script: String, timeoutMs: Long): ShellResult {
            scripts += script
            timeouts += timeoutMs
            return result
        }
    }

    private val sha = "ab".repeat(32)

    @Test
    fun installChecksTheStagedZipThenRunsTheManagerCommand() {
        val shell = FakeShell()

        assertEquals(BridgeModuleResult.Done, ShellModuleBridge(shell).install(sha))

        val script = shell.scripts.single()
        assertTrue(script.contains("[ -f ${RootModuleFiles.STAGED_ZIP} ]"))
        assertTrue(script.contains("sha256sum < ${RootModuleFiles.STAGED_ZIP}"))
        assertTrue(script.contains("= \"$sha\" ]"))
        assertTrue(script.contains("magisk --install-module ${RootModuleFiles.STAGED_ZIP}"))
        assertTrue(script.contains("module install ${RootModuleFiles.STAGED_ZIP}"))
        assertTrue(script.indexOf("sha256sum") < script.indexOf("--install-module"), "the hash check runs first")
        assertEquals(ShellModuleBridge.INSTALL_TIMEOUT_MS, shell.timeouts.single())
    }

    @Test
    fun aValueThatIsNotASha256NeverReachesTheShell() {
        val shell = FakeShell()
        for (bad in listOf("", "AB".repeat(32), "ab".repeat(31), "${"ab".repeat(31)}a'", "x; reboot")) {
            assertEquals(BridgeModuleResult.Refused(ShellModuleBridge.CODE_BAD_SHA), ShellModuleBridge(shell).install(bad))
        }
        assertTrue(shell.scripts.isEmpty())
        assertFailsWith<IllegalArgumentException> { ShellModuleBridge.installScript("x; reboot") }
    }

    @Test
    fun theScriptsHoldOnlyFixedText() {
        val install = ShellModuleBridge.installScript(sha)
        val remove = ShellModuleBridge.SCRIPT_REMOVE
        assertEquals(install, ShellModuleBridge.installScript(sha), "same input, same script")
        assertFalse(remove.contains("--remove-modules"), "never removes every module")
        assertFalse(install.contains("--remove-modules"))
        assertFalse(remove.contains("rm "), "remove only sets the remove flag")
        assertTrue(remove.contains("module uninstall ${RootModuleFiles.MODULE_ID}"))
        assertTrue(remove.contains("/data/adb/modules/${RootModuleFiles.MODULE_ID}/remove") || remove.contains("\"\$D/remove\""))
    }

    @Test
    fun exitCodesMapToFixedResults() {
        val shell = FakeShell()
        val bridge = ShellModuleBridge(shell)
        val cases = mapOf(
            ShellModuleBridge.EXIT_NO_STAGED_ZIP to BridgeModuleResult.Refused(ShellModuleBridge.CODE_NO_STAGED_ZIP),
            ShellModuleBridge.EXIT_HASH_MISMATCH to BridgeModuleResult.Refused(ShellModuleBridge.CODE_HASH_MISMATCH),
            ShellModuleBridge.EXIT_NO_MANAGER to BridgeModuleResult.Refused(ShellModuleBridge.CODE_NO_MANAGER),
            -1 to BridgeModuleResult.Unavailable,
        )
        for ((code, expected) in cases) {
            shell.result = ShellResult(code, "")
            assertEquals(expected, bridge.install(sha), "exit $code")
        }
        shell.result = ShellResult(ShellModuleBridge.EXIT_NOT_INSTALLED, "")
        assertEquals(BridgeModuleResult.Refused(ShellModuleBridge.CODE_NOT_INSTALLED), bridge.remove())
    }

    @Test
    fun aManagerFailureKeepsTheEndOfItsOutput() {
        val long = "x".repeat(ShellModuleBridge.MAX_OUTPUT_CHARS) + "! Unzip error"
        val shell = FakeShell(ShellResult(1, long))

        val result = ShellModuleBridge(shell).install(sha) as BridgeModuleResult.Failed

        assertEquals(ShellModuleBridge.MAX_OUTPUT_CHARS, result.output.length)
        assertTrue(result.output.endsWith("! Unzip error"))
        shell.result = ShellResult(7, "  ")
        assertEquals(BridgeModuleResult.Failed("exit 7"), ShellModuleBridge(shell).remove())
    }

    @Test
    fun removeUsesItsOwnTimeout() {
        val shell = FakeShell()

        assertEquals(BridgeModuleResult.Done, ShellModuleBridge(shell).remove())
        assertEquals(ShellModuleBridge.REMOVE_TIMEOUT_MS, shell.timeouts.single())
    }
}
