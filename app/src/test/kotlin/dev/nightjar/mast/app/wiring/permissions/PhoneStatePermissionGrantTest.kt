package dev.nightjar.mast.app.wiring.permissions

import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.app.wiring.permissions.PhoneStatePermissionGrant.Companion.PERMISSIONS
import dev.nightjar.mast.app.wiring.permissions.PhoneStatePermissionGrant.Companion.READ_PHONE_STATE
import dev.nightjar.mast.bridge.launcher.BridgeLauncher
import org.junit.Assert.assertThrows
import org.junit.Test

class PhoneStatePermissionGrantTest {
    private val granted = HashSet<String>()
    private val scripts = ArrayList<String>()

    /** A root shell that grants each `pm grant` line it sees, except the permissions in [refuse]. */
    private inner class FakeShell(
        private val exitCode: Int = 0,
        private val uid: String = "0",
        private val refuse: Set<String> = emptySet(),
        private val error: Exception? = null,
    ) : BridgeLauncher.RootShell {
        override fun run(script: String, timeoutMs: Long): BridgeLauncher.ShellResult {
            scripts += script
            error?.let { throw it }
            if (exitCode >= 0 && uid == "0") {
                for (line in script.lines()) {
                    val parts = line.split(' ')
                    if (parts.size >= 4 && parts[0] == "pm" && parts[1] == "grant" && parts[3] !in refuse) granted += parts[3]
                }
            }
            return BridgeLauncher.ShellResult(exitCode, if (exitCode >= 0) "$uid\n" else "")
        }
    }

    private fun grant(shell: BridgeLauncher.RootShell, isGranted: (String) -> Boolean = { it in granted }) =
        PhoneStatePermissionGrant(PACKAGE, isGranted, shell)

    @Test
    fun theOnlyPermissionIsThePhoneState() {
        // No SMS permission and no outgoing call permission: the app never asks for them.
        assertThat(PERMISSIONS).containsExactly(READ_PHONE_STATE)
    }

    @Test
    fun theMissingPermissionIsGrantedInOneShellRun() {
        val outcomes = grant(FakeShell()).grantMissing()

        assertThat(outcomes).containsExactly(READ_PHONE_STATE, PermissionGrantOutcome.GRANTED)
        assertThat(scripts).hasSize(1)
    }

    @Test
    fun noShellRunsWhenEveryPermissionIsGranted() {
        granted += PERMISSIONS

        val outcomes = grant(FakeShell()).grantMissing()

        assertThat(outcomes.values.toSet()).containsExactly(PermissionGrantOutcome.ALREADY_GRANTED)
        assertThat(scripts).isEmpty()
    }

    @Test
    fun theScriptChecksRootFirstAndGrantsOnlyThePhoneState() {
        val script = grant(FakeShell()).script(listOf(READ_PHONE_STATE))
        val lines = script.lines()

        assertThat(lines.first()).isEqualTo("id -u")
        assertThat(lines.any { it.startsWith("pm grant $PACKAGE $READ_PHONE_STATE") }).isTrue()
        assertThat(script).doesNotContain("set-permission-flags")
        assertThat(script).doesNotContain("SMS")
        assertThat(script).endsWith("exit 0\n")
    }

    @Test
    fun aGrantThatExitsZeroButDoesNotStickIsReportedAsNotGranted() {
        // The exit status is not trusted. The state check decides.
        val outcomes = grant(FakeShell(refuse = setOf(READ_PHONE_STATE))).grantMissing()

        assertThat(outcomes[READ_PHONE_STATE]).isEqualTo(PermissionGrantOutcome.NOT_GRANTED)
    }

    @Test
    fun aShellThatDoesNotStartGivesNoRoot() {
        val outcomes = grant(FakeShell(exitCode = -1)).grantMissing()

        assertThat(outcomes.values.toSet()).containsExactly(PermissionGrantOutcome.NO_ROOT)
    }

    @Test
    fun aShellThatIsNotRootGivesNoRoot() {
        // For example the root prompt was refused, and the shell runs as the app user.
        val outcomes = grant(FakeShell(exitCode = 1, uid = "10234")).grantMissing()

        assertThat(outcomes.values.toSet()).containsExactly(PermissionGrantOutcome.NO_ROOT)
    }

    @Test
    fun aShellThatThrowsGivesNoRootAndDoesNotThrow() {
        val outcomes = grant(FakeShell(error = IllegalStateException("broken"))).grantMissing()

        assertThat(outcomes.values.toSet()).containsExactly(PermissionGrantOutcome.NO_ROOT)
    }

    @Test
    fun aStateReadThatThrowsCountsAsNotGranted() {
        val outcomes = grant(FakeShell(exitCode = -1)) { throw SecurityException("read failed") }.grantMissing()

        assertThat(scripts).hasSize(1)
        assertThat(outcomes.values.toSet()).containsExactly(PermissionGrantOutcome.NO_ROOT)
    }

    @Test
    fun aPackageNameThatIsNotValidIsRefused() {
        for (bad in listOf("", "app", "dev.nightjar.mast; reboot", "dev.nightjar..mast", "1dev.mast")) {
            assertThrows(IllegalArgumentException::class.java) { PhoneStatePermissionGrant(bad, { false }, FakeShell()) }
        }
    }

    private companion object {
        const val PACKAGE = "dev.nightjar.mast"
    }
}
