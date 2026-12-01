package dev.nightjar.mast.app.wiring.bringup

import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.bridge.launcher.BridgeLauncher
import dev.nightjar.mast.dal.api.model.CommandOutcome
import org.junit.Assert.assertThrows
import org.junit.Test

class LauncherPartsTest {

    private val sha = "a".repeat(64)

    @Test
    fun theConstantNameFollowsTheBuildNaming() {
        assertThat(BridgeBinarySha.constantName("arm64-v8a")).isEqualTo("BRIDGE_SHA256_ARM64_V8A")
        assertThat(BridgeBinarySha.constantName("x86_64")).isEqualTo("BRIDGE_SHA256_X86_64")
    }

    @Test
    fun theFirstAbiWithABuiltBinaryWins() {
        val values = mapOf("BRIDGE_SHA256_X86_64" to sha)
        assertThat(BridgeBinarySha.forAbis(listOf("arm64-v8a", "x86_64"), values::get)).isEqualTo(sha)
    }

    @Test
    fun anEmptyOrMissingConstantMeansNotBuilt() {
        val values = mapOf("BRIDGE_SHA256_ARM64_V8A" to "  ")
        assertThat(BridgeBinarySha.forAbis(listOf("arm64-v8a", "armeabi-v7a"), values::get)).isEmpty()
        assertThat(BridgeBinarySha.forAbis(emptyList()) { sha }).isEmpty()
        assertThat(BridgeBinarySha.forAbis(listOf(""), { sha })).isEmpty()
    }

    @Test
    fun aMissingBuildConfigFieldReadsAsNull() {
        assertThat(BridgeBinarySha.buildConfigValue("NO_SUCH_FIELD_FOR_TEST")).isNull()
    }

    @Test
    fun aLiveSessionAnswersTheProbeWithoutAnyOtherCheck() {
        var listenChecks = 0
        val probe = SessionAwareBridgeProbe(sessionUp = { true }, listening = { listenChecks++; false })

        assertThat(probe.isAlive()).isTrue()
        assertThat(listenChecks).isEqualTo(0)
    }

    @Test
    fun withoutASessionTheProbeAsksWhetherTheSocketListens() {
        assertThat(SessionAwareBridgeProbe(sessionUp = { false }, listening = { true }).isAlive()).isTrue()
        assertThat(SessionAwareBridgeProbe(sessionUp = { false }, listening = { false }).isAlive()).isFalse()
    }

    @Test
    fun failingProbeInputsReadAsNotAlive() {
        val probe = SessionAwareBridgeProbe(
            sessionUp = { throw IllegalStateException("closed") },
            listening = { throw IllegalStateException("no shell") },
        )

        assertThat(probe.isAlive()).isFalse()
    }

    @Test
    fun theListenCheckReadsTheSocketTableAndNeverConnects() {
        val scripts = ArrayList<String>()
        val check = RootSocketListenCheck(
            shell = object : BridgeLauncher.RootShell {
                override fun run(script: String, timeoutMs: Long): BridgeLauncher.ShellResult {
                    scripts += script
                    return BridgeLauncher.ShellResult(0, "")
                }
            },
            socketName = "test_bridge",
        )

        assertThat(check()).isTrue()
        assertThat(scripts.single()).contains("/proc/net/unix")
        assertThat(scripts.single()).contains(" 00010000 ")
        assertThat(scripts.single()).contains("@test_bridge$")
    }

    @Test
    fun theListenCheckPatternMatchesOnlyTheListeningSocket() {
        val check = RootSocketListenCheck(shell = shell(1), socketName = "test_bridge")
        val pattern = Regex(check.script.substringAfter("grep -qE '").substringBefore("' /proc/net/unix"))

        assertThat(pattern.matches("0000000000000000: 00000002 00000000 00010000 0001 01 4242 @test_bridge")).isTrue()
        // The socket of an accepted connection: same name, connected, no accept flag.
        assertThat(pattern.matches("0000000000000000: 00000003 00000000 00000000 0001 03 4243 @test_bridge")).isFalse()
        assertThat(pattern.matches("0000000000000000: 00000002 00000000 00010000 0001 01 4244 @test_bridge2")).isFalse()
    }

    @Test
    fun theListenCheckIsFalseWhenTheShellFailsOrFindsNothing() {
        assertThat(RootSocketListenCheck(shell = shell(1))()).isFalse()
        assertThat(RootSocketListenCheck(shell = shell(-1))()).isFalse()
        assertThat(RootSocketListenCheck(shell = shell(error = IllegalStateException("su missing")))()).isFalse()
    }

    @Test
    fun anUnsafeSocketNameIsRejected() {
        assertThrows(IllegalArgumentException::class.java) {
            RootSocketListenCheck(shell = shell(0), socketName = "x' ; rm")
        }
    }

    private fun shell(exitCode: Int = 0, error: Exception? = null) = object : BridgeLauncher.RootShell {
        override fun run(script: String, timeoutMs: Long): BridgeLauncher.ShellResult {
            error?.let { throw it }
            return BridgeLauncher.ShellResult(exitCode, "")
        }
    }

    @Test
    fun theStopperReportsOnlyASuccessfulShutdown() {
        assertThat(CommandBridgeStopper { CommandOutcome.Success(ByteArray(0)) }.requestShutdown()).isTrue()
        assertThat(CommandBridgeStopper { CommandOutcome.Timeout }.requestShutdown()).isFalse()
        assertThat(CommandBridgeStopper { CommandOutcome.Failed("no session") }.requestShutdown()).isFalse()
        assertThat(CommandBridgeStopper { throw IllegalStateException("closed") }.requestShutdown()).isFalse()
    }
}
