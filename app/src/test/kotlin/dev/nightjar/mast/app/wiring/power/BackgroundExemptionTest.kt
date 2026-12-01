package dev.nightjar.mast.app.wiring.power

import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.bridge.launcher.BridgeLauncher
import org.junit.Assert.assertThrows
import org.junit.Test

class BackgroundExemptionTest {

    private class RecordingShell(
        private val exitCode: Int = 0,
        private val stdout: String = "0\n",
        private val error: Exception? = null,
    ) : BridgeLauncher.RootShell {
        val scripts = mutableListOf<String>()

        override fun run(script: String, timeoutMs: Long): BridgeLauncher.ShellResult {
            scripts += script
            error?.let { throw it }
            return BridgeLauncher.ShellResult(exitCode, stdout)
        }
    }

    private fun step(name: String, script: String?) = object : BackgroundExemptionStep {
        override val name: String = name

        override fun script(packageName: String): String? = script
    }

    @Test
    fun theAndroidPartNamesOnlyTheOwnPackage() {
        val script = BackgroundExemption.aospScript(PACKAGE)

        assertThat(script).contains("cmd deviceidle whitelist +$PACKAGE")
        assertThat(script).contains("cmd appops set $PACKAGE RUN_ANY_IN_BACKGROUND allow")
        assertThat(script).contains("cmd appops set $PACKAGE RUN_IN_BACKGROUND allow")
        assertThat(script).contains("am set-standby-bucket $PACKAGE active")
        val packages = Regex("[a-z]+\\.[a-z]+\\.[a-z]+").findAll(script).map { it.value }.toSet()
        assertThat(packages).containsExactly(PACKAGE)
    }

    @Test
    fun theAndroidPartReadsBeforeItWrites() {
        val script = BackgroundExemption.aospScript(PACKAGE)

        assertThat(script.indexOf("dumpsys deviceidle whitelist"))
            .isLessThan(script.indexOf("cmd deviceidle whitelist +"))
        assertThat(script.indexOf("cmd appops get")).isLessThan(script.indexOf("cmd appops set"))
        assertThat(script.indexOf("am get-standby-bucket")).isLessThan(script.indexOf("am set-standby-bucket"))
        // Active and exempted buckets are kept as they are.
        assertThat(script).contains("5|10) echo aosp_bucket=kept")
    }

    @Test
    fun anInvalidPackageNameIsRefused() {
        assertThrows(IllegalArgumentException::class.java) { BackgroundExemption.aospScript("a; reboot") }
        assertThrows(IllegalArgumentException::class.java) {
            BackgroundExemption("x.y;rm", emptyList(), RecordingShell())
        }
    }

    @Test
    fun oneShellCallRunsTheRootCheckTheAndroidPartAndEachOemPart() {
        val shell = RecordingShell()
        val exemption = BackgroundExemption(
            PACKAGE,
            listOf(step("a", "echo oem_a=kept"), step("b", null), step("c", "echo oem_c=set\n")),
            shell,
        )

        exemption.apply()

        assertThat(shell.scripts).hasSize(1)
        val script = shell.scripts.single()
        assertThat(script).startsWith("id -u\n")
        assertThat(script.indexOf("aosp_bucket")).isLessThan(script.indexOf("echo oem_a=kept\n"))
        assertThat(script.indexOf("echo oem_a=kept\n")).isLessThan(script.indexOf("echo oem_c=set\n"))
        assertThat(script).endsWith("exit 0\n")
    }

    @Test
    fun theResultHoldsTheKeyValueLines() {
        val shell = RecordingShell(
            stdout = "0\naosp_idle=kept\naosp_appops=set\nnoise line\naosp_bucket=kept\noplus_freezer=no_row\n",
        )

        val result = BackgroundExemption(PACKAGE, emptyList(), shell).apply()

        assertThat(result).containsExactly(
            "aosp_idle", "kept",
            "aosp_appops", "set",
            "aosp_bucket", "kept",
            "oplus_freezer", "no_row",
        )
    }

    @Test
    fun withoutRootTheResultSaysSo() {
        assertThat(BackgroundExemption(PACKAGE, emptyList(), RecordingShell(stdout = "10439\naosp_idle=set\n")).apply())
            .containsExactly("root", "no")
        assertThat(BackgroundExemption(PACKAGE, emptyList(), RecordingShell(exitCode = -1, stdout = "")).apply())
            .containsExactly("root", "no")
        val failing = RecordingShell(error = IllegalStateException("su"))
        assertThat(BackgroundExemption(PACKAGE, emptyList(), failing).apply())
            .containsExactly("root", "no")
    }

    @Test
    fun aStepThatThrowsIsLeftOutAndTheRestStillRuns() {
        val shell = RecordingShell()
        val broken = object : BackgroundExemptionStep {
            override val name: String = "broken"

            override fun script(packageName: String): String? = throw IllegalStateException("profile")
        }

        BackgroundExemption(PACKAGE, listOf(broken, step("ok", "echo oem_ok=kept")), shell).apply()

        assertThat(shell.scripts.single()).contains("echo oem_ok=kept")
    }

    private companion object {
        const val PACKAGE = "dev.nightjar.mast"
    }

    @Test
    fun aResultValueMayHoldDigits() {
        val shell = RecordingShell(stdout = "0\noplus_freezer_prior=3_0\noplus_freezer=set\n")

        assertThat(BackgroundExemption(PACKAGE, emptyList(), shell).apply())
            .containsExactly("oplus_freezer_prior", "3_0", "oplus_freezer", "set")
    }
}
