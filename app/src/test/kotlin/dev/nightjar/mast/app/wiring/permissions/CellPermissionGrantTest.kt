package dev.nightjar.mast.app.wiring.permissions

import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.app.wiring.permissions.CellPermissionGrant.Companion.ACCESS_BACKGROUND_LOCATION
import dev.nightjar.mast.app.wiring.permissions.CellPermissionGrant.Companion.ACCESS_COARSE_LOCATION
import dev.nightjar.mast.app.wiring.permissions.CellPermissionGrant.Companion.ACCESS_FINE_LOCATION
import dev.nightjar.mast.app.wiring.permissions.CellPermissionGrant.Companion.PERMISSIONS
import dev.nightjar.mast.bridge.launcher.BridgeLauncher
import org.junit.Assert.assertThrows
import org.junit.Test

class CellPermissionGrantTest {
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
        CellPermissionGrant(PACKAGE, isGranted, shell)

    @Test
    fun everyMissingPermissionIsGrantedInOneShellRun() {
        val outcomes = grant(FakeShell()).grantMissing()

        assertThat(outcomes).containsExactly(
            ACCESS_COARSE_LOCATION, PermissionGrantOutcome.GRANTED,
            ACCESS_FINE_LOCATION, PermissionGrantOutcome.GRANTED,
            ACCESS_BACKGROUND_LOCATION, PermissionGrantOutcome.GRANTED,
        )
        assertThat(scripts).hasSize(1)
    }

    @Test
    fun onlyBackgroundLocationIsGrantedWhenTheForegroundOnesAreHeld() {
        // The state of the reference phone: fine and coarse location granted, background not.
        granted += ACCESS_FINE_LOCATION
        granted += ACCESS_COARSE_LOCATION

        val outcomes = grant(FakeShell()).grantMissing()

        assertThat(outcomes[ACCESS_FINE_LOCATION]).isEqualTo(PermissionGrantOutcome.ALREADY_GRANTED)
        assertThat(outcomes[ACCESS_BACKGROUND_LOCATION]).isEqualTo(PermissionGrantOutcome.GRANTED)
        assertThat(scripts.single()).doesNotContain(ACCESS_FINE_LOCATION)
    }

    @Test
    fun noShellRunsWhenEveryPermissionIsGranted() {
        granted += PERMISSIONS

        val outcomes = grant(FakeShell()).grantMissing()

        assertThat(outcomes.values.toSet()).containsExactly(PermissionGrantOutcome.ALREADY_GRANTED)
        assertThat(scripts).isEmpty()
    }

    @Test
    fun foregroundLocationIsGrantedBeforeBackgroundLocation() {
        val script = grant(FakeShell()).script(PERMISSIONS)

        val fine = script.indexOf("pm grant $PACKAGE $ACCESS_FINE_LOCATION")
        val background = script.indexOf("pm grant $PACKAGE $ACCESS_BACKGROUND_LOCATION")
        assertThat(fine).isAtLeast(0)
        assertThat(background).isGreaterThan(fine)
    }

    @Test
    fun backgroundLocationGetsTheExemptionFlagFirstAndOnlyOnTheOwnPackage() {
        val script = grant(FakeShell()).script(listOf(ACCESS_BACKGROUND_LOCATION))

        val flag = script.indexOf(
            "pm set-permission-flags $PACKAGE $ACCESS_BACKGROUND_LOCATION ${CellPermissionGrant.INSTALLER_EXEMPT_FLAG}",
        )
        assertThat(flag).isAtLeast(0)
        assertThat(script.indexOf("pm grant $PACKAGE $ACCESS_BACKGROUND_LOCATION")).isGreaterThan(flag)
        assertThat(script.lines().first()).isEqualTo("id -u")
        val commands = script.lines().filter { it.startsWith("pm ") }
        assertThat(commands.all { it.contains(" $PACKAGE ") }).isTrue()
    }

    @Test
    fun refusedGrantIsNotGranted() {
        val outcomes = grant(FakeShell(refuse = setOf(ACCESS_BACKGROUND_LOCATION))).grantMissing()

        assertThat(outcomes[ACCESS_BACKGROUND_LOCATION]).isEqualTo(PermissionGrantOutcome.NOT_GRANTED)
        assertThat(outcomes[ACCESS_FINE_LOCATION]).isEqualTo(PermissionGrantOutcome.GRANTED)
    }

    @Test
    fun shellThatIsNotRootGivesNoRoot() {
        val outcomes = grant(FakeShell(uid = "2000")).grantMissing()

        assertThat(outcomes.values.toSet()).containsExactly(PermissionGrantOutcome.NO_ROOT)
    }

    @Test
    fun shellThatDidNotStartGivesNoRoot() {
        val outcomes = grant(FakeShell(exitCode = -1)).grantMissing()

        assertThat(outcomes.values.toSet()).containsExactly(PermissionGrantOutcome.NO_ROOT)
    }

    @Test
    fun shellErrorNeverThrows() {
        val outcomes = grant(FakeShell(error = IllegalStateException("su missing"))).grantMissing()

        assertThat(outcomes.values.toSet()).containsExactly(PermissionGrantOutcome.NO_ROOT)
    }

    @Test
    fun failingGrantReadCountsAsNotGranted() {
        val outcomes = grant(FakeShell(), isGranted = { throw SecurityException("no access") }).grantMissing()

        assertThat(outcomes.values.toSet()).containsExactly(PermissionGrantOutcome.NOT_GRANTED)
    }

    @Test
    fun invalidPackageNameIsRejected() {
        assertThrows(IllegalArgumentException::class.java) {
            CellPermissionGrant("bad; rm", { false }, FakeShell())
        }
    }

    private companion object {
        const val PACKAGE = "dev.nightjar.mast"
    }
}
