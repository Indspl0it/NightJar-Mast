package dev.nightjar.mast.bridge.module

import dev.nightjar.mast.bridge.launcher.BridgeLauncher
import dev.nightjar.mast.bridge.launcher.BridgeLauncher.ShellResult
import java.io.File
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import org.junit.Test

class RootModuleFilesTest {

    /** A root shell that answers with a fixed result and records every script. */
    private class FakeShell(var result: ShellResult = ShellResult(0, "")) : BridgeLauncher.RootShell {
        val scripts = mutableListOf<String>()

        override fun run(script: String, timeoutMs: Long): ShellResult {
            scripts += script
            return result
        }
    }

    private val sha = "ab".repeat(32)
    private val zip = File("/data/user/0/dev.nightjar.mast/cache/module/nightjar-mast.zip")

    @Test
    fun stageRunsTheFixedScriptWithTheCheckedPathAndHash() {
        val shell = FakeShell()

        assertNull(RootModuleFiles(shell) { it.invariantSeparatorsPath }.stage(zip, sha))

        val script = shell.scripts.single()
        assertTrue(script.contains("cp '${zip.invariantSeparatorsPath}' ${RootModuleFiles.STAGED_ZIP}.partial"))
        assertTrue(script.contains("= \"$sha\" ]"))
        assertTrue(script.contains("chmod 0600 ${RootModuleFiles.STAGED_ZIP}.partial"))
        assertTrue(script.contains("mv -f ${RootModuleFiles.STAGED_ZIP}.partial ${RootModuleFiles.STAGED_ZIP}"))
        assertEquals("/data/adb/nightjar-mast/staging/nightjar-mast.zip", RootModuleFiles.STAGED_ZIP)
    }

    @Test
    fun stageRefusesUnsafePathsAndBadHashesWithoutAShell() {
        val shell = FakeShell()
        val files = RootModuleFiles(shell) { it.invariantSeparatorsPath }

        assertEquals("unsafe zip path", files.stage(File("/data/x'; reboot; '.zip"), sha))
        assertEquals("unsafe zip path", files.stage(File("/data/../x.zip"), sha))
        assertEquals("not a sha256", files.stage(zip, "AB".repeat(32)))
        assertTrue(shell.scripts.isEmpty())
        assertFailsWith<IllegalArgumentException> { RootModuleFiles.stageScript("relative.zip", sha) }
    }

    @Test
    fun stageExitCodesMapToReasons() {
        val cases = mapOf(
            RootModuleFiles.STAGE_COPY_FAILED to "copy failed",
            RootModuleFiles.STAGE_HASH_FAILED to "staged copy does not match",
            RootModuleFiles.STAGE_MOVE_FAILED to "permission or move failed",
            -1 to "root shell did not run",
            7 to "staging script exit 7",
        )
        for ((code, reason) in cases) {
            val files = RootModuleFiles(FakeShell(ShellResult(code, ""))) { it.invariantSeparatorsPath }
            assertEquals(reason, files.stage(zip, sha), "exit $code")
        }
    }

    @Test
    fun clearRemovesTheStagedAndPartialFiles() {
        val shell = FakeShell()

        assertTrue(RootModuleFiles(shell).clearStaging())

        assertEquals(
            "rm -f /data/adb/nightjar-mast/staging/nightjar-mast.zip /data/adb/nightjar-mast/staging/nightjar-mast.zip.partial\n",
            shell.scripts.single(),
        )
        assertFalse(RootModuleFiles(FakeShell(ShellResult(1, ""))).clearStaging())
    }

    @Test
    fun readParsesActivePendingAndFlags() {
        val output = """
            |pending.present=1
            |pending.version=2.0
            |pending.versionCode=20
            |active.present=1
            |active.version=1.0
            |active.versionCode=10
            |remove=1
            |disable=1
            |""".trimMargin()

        val folders = RootModuleFiles(FakeShell(ShellResult(0, output))).readFolders()

        assertEquals(
            ModuleFolders(
                active = ModuleVersion(10, "1.0"),
                pending = ModuleVersion(20, "2.0"),
                removeMarked = true,
                disabled = true,
            ),
            folders,
        )
    }

    @Test
    fun readWithNoModuleIsNotInstalled() {
        val folders = RootModuleFiles(FakeShell(ShellResult(0, ""))).readFolders()

        assertEquals(ModuleFolders(null, null, removeMarked = false, disabled = false), folders)
    }

    @Test
    fun aModulePropWithoutAValidVersionCodeIsUnknown() {
        for (bad in listOf("active.present=1\nactive.version=1.0\n", "active.present=1\nactive.versionCode=-3\n",
            "pending.present=1\npending.versionCode=abc\n")) {
            assertNull(RootModuleFiles.parseFolders(bad), bad)
        }
    }

    @Test
    fun aFailedReadIsUnknown() {
        assertNull(RootModuleFiles(FakeShell(ShellResult(30, ""))).readFolders())
        assertNull(RootModuleFiles(FakeShell(ShellResult(-1, ""))).readFolders())
    }

    @Test
    fun versionNamesAreCleanedAndBounded() {
        val output = "active.present=1\nactive.versionCode=5\nactive.version=1.0\u0007" + "x".repeat(200) + "\n"

        val active = RootModuleFiles.parseFolders(output)?.active

        assertEquals(5L, active?.versionCode)
        assertEquals(RootModuleFiles.MAX_VERSION_NAME_CHARS, active?.versionName?.length)
        assertFalse(active?.versionName.orEmpty().any { it.isISOControl() })
    }

    @Test
    fun theFirstValueOfAKeyWins() {
        val output = "active.present=1\nactive.versionCode=5\nactive.versionCode=99\n"

        assertEquals(5L, RootModuleFiles.parseFolders(output)?.active?.versionCode)
    }
}
