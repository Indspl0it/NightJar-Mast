package dev.nightjar.mast.app.wiring.rootbinder

import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.app.wiring.capabilities.PortControls
import dev.nightjar.mast.bridge.launcher.BridgeLauncher
import dev.nightjar.mast.dal.api.capability.CapabilityId
import dev.nightjar.mast.dal.registry.capability.CapabilityRegistry
import dev.nightjar.mast.dal.registry.capability.ProbeOutcome
import dev.nightjar.mast.dal.registry.capability.RuntimeProbe
import dev.nightjar.mast.enforcement.mechanisms.rootbinder.NetworkTypeReason
import dev.nightjar.mast.enforcement.mechanisms.rootbinder.RootBinderFrames
import dev.nightjar.mast.enforcement.mechanisms.rootbinder.RootBinderRequest
import dev.nightjar.mast.enforcement.mechanisms.rootbinder.RootBinderServer
import dev.nightjar.mast.enforcement.mechanisms.rootbinder.RootHelperCommand
import dev.nightjar.mast.enforcement.mechanisms.rootbinder.RootToggle
import dev.nightjar.mast.enforcement.mechanisms.rootbinder.TelephonyCalls
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertThrows
import org.junit.Test
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.io.PipedInputStream
import java.io.PipedOutputStream

class RootBinderWiringTest {
    // ---------------------------------------------------------------------------------------------
    // Long-lived helper process

    /** A phone service with one synthetic subscription in slot 0. */
    private class Calls : TelephonyCalls {
        override fun subscriptionOf(slot: Int): Int? = if (slot == 0) 11 else null
        override fun getAllowedNetworkTypes(subId: Int, reason: NetworkTypeReason): Long = 0b1011L
        override fun setAllowedNetworkTypes(subId: Int, reason: NetworkTypeReason, mask: Long): Boolean = true
        override fun getToggle(toggle: RootToggle, subId: Int?): Boolean = true
        override fun setToggle(toggle: RootToggle, subId: Int?, enabled: Boolean): Boolean? = null
    }

    /**
     * A duplex root shell that runs the stream-mode helper server in a thread of this process, on
     * pipes, and keeps each script. Each [openDuplex] is one root process start.
     */
    private class FakeDuplexShell(private val starts: Boolean = true) : BridgeLauncher.RootDuplexShell {
        val scripts = mutableListOf<String>()

        override fun openDuplex(script: String): BridgeLauncher.RootDuplex? {
            scripts += script
            if (!starts) return null
            val toHelper = PipedOutputStream()
            val helperIn = PipedInputStream(toHelper, PIPE_BYTES)
            val fromHelper = PipedInputStream(PIPE_BYTES)
            val helperOut = PipedOutputStream(fromHelper)
            val server = RootBinderServer(Calls(), isRoot = { true })
            val thread = Thread {
                try {
                    server.serve(helperIn, helperOut)
                } finally {
                    helperOut.close()
                }
            }
            thread.isDaemon = true
            thread.start()
            return object : BridgeLauncher.RootDuplex {
                override val input: OutputStream = toHelper
                override val output: InputStream = fromHelper
                override fun isAlive(): Boolean = thread.isAlive

                override fun destroy() {
                    toHelper.close()
                    fromHelper.close()
                    thread.join(JOIN_MS)
                }
            }
        }
    }

    private val apk = "/data/app/~~abc==/dev.nightjar.mast-xyz==/base.apk"

    /** The protobuf request "get allowed network types, slot 0, user reason", ID 1. */
    private val request = byteArrayOf(0x08, 0x01, 0x10, 0x01, 0x18, 0x00, 0x20, 0x00)

    @Test
    fun `one helper start answers many requests`() = runTest {
        val shell = FakeDuplexShell()
        val process = checkNotNull(ShellRootHelperLauncher(shell) { apk }.start())

        repeat(REQUESTS) {
            RootBinderFrames.write(process.requests, request)
            val answer = checkNotNull(RootBinderFrames.read(process.responses))
            // id 1, status OK, long value 0b1011.
            assertThat(answer.map { it.toInt() }).containsExactly(0x08, 0x01, 0x10, 0x01, 0x18, 0x0B).inOrder()
        }

        assertThat(shell.scripts).containsExactly(RootHelperCommand.streamScript(apk))
        assertThat(process.isAlive()).isTrue()
        process.destroy()
    }

    @Test
    fun `the start script execs the helper in stream mode with only the APK path`() {
        val script = RootHelperCommand.streamScript(apk)

        assertThat(script).isEqualTo(
            "export CLASSPATH=$apk\nexec app_process / ${RootHelperCommand.MAIN_CLASS} 2>/dev/null\n",
        )
        assertThat(script).doesNotContain(RootHelperCommand.ONCE_FLAG)
    }

    @Test
    fun `no helper starts when the root shell does not start`() = runTest {
        assertThat(ShellRootHelperLauncher(FakeDuplexShell(starts = false)) { apk }.start()).isNull()
    }

    @Test
    fun `no helper starts without a valid APK path`() = runTest {
        val shell = FakeDuplexShell()
        assertThat(ShellRootHelperLauncher(shell) { null }.start()).isNull()
        assertThat(ShellRootHelperLauncher(shell) { "/sdcard/x.apk" }.start()).isNull()
        assertThat(ShellRootHelperLauncher(shell) { "/data/app/x/base.apk; id" }.start()).isNull()
        assertThat(shell.scripts).isEmpty()
    }

    @Test
    fun `destroy ends the helper and a later write fails`() = runTest {
        val process = checkNotNull(ShellRootHelperLauncher(FakeDuplexShell()) { apk }.start())

        process.destroy()

        assertThat(process.isAlive()).isFalse()
        assertThrows(IOException::class.java) { RootBinderFrames.write(process.requests, request) }
    }

    // ---------------------------------------------------------------------------------------------
    // Capability overrides

    private val n1 = CapabilityId("ctl.n1.mode")
    private val allowed = CapabilityId("ctl.net_type.allowed_types")

    @Test
    fun `a method that threw makes its capability fail, and a later success releases it`() {
        val registry = CapabilityRegistry()
        val overrides = RootBinderCapabilityOverrides(registry)

        overrides.apply(mapOf("isN1ModeEnabled" to "api_throws", "setAllowedNetworkTypesForReason" to "api_throws"))

        val probe = RuntimeProbe(RootBinderCapabilityOverrides.PROBE_ID, ProbeOutcome.Failed("cap_reason_probe_failed"))
        assertThat(registry.inputs.runtime[n1]).isEqualTo(probe)
        assertThat(registry.inputs.runtime[allowed]).isEqualTo(probe)
        assertThat(overrides.overridden).containsExactly(n1, allowed)

        overrides.apply(mapOf("isN1ModeEnabled" to "api_throws"))

        assertThat(registry.inputs.runtime).doesNotContainKey(allowed)
        assertThat(registry.inputs.runtime[n1]).isEqualTo(probe)
    }

    @Test
    fun `a method that the modem does not support gives the modem reason`() {
        val registry = CapabilityRegistry()
        val overrides = RootBinderCapabilityOverrides(registry)

        overrides.apply(mapOf("isN1ModeEnabled" to "modem_unsupported", "setAllowedNetworkTypesForReason" to "api_throws"))

        assertThat(registry.inputs.runtime[n1])
            .isEqualTo(RuntimeProbe(RootBinderCapabilityOverrides.PROBE_ID, ProbeOutcome.Failed("cap_reason_modem_unsupported")))
        assertThat(registry.inputs.runtime[allowed])
            .isEqualTo(RuntimeProbe(RootBinderCapabilityOverrides.PROBE_ID, ProbeOutcome.Failed("cap_reason_probe_failed")))
    }

    @Test
    fun `an older probe comes back and a newer foreign probe stays`() {
        val registry = CapabilityRegistry()
        val older = RuntimeProbe("bridge_health", ProbeOutcome.Failed("cap_reason_no_root"))
        registry.update { it.copy(runtime = mapOf(n1 to older)) }
        val overrides = RootBinderCapabilityOverrides(registry)

        overrides.apply(mapOf("setN1ModeEnabled" to "api_missing"))
        overrides.apply(emptyMap())

        assertThat(registry.inputs.runtime[n1]).isEqualTo(older)

        overrides.apply(mapOf("setN1ModeEnabled" to "api_missing"))
        val newer = RuntimeProbe("other", ProbeOutcome.Passed)
        registry.update { it.copy(runtime = it.runtime + (n1 to newer)) }
        overrides.apply(emptyMap())

        assertThat(registry.inputs.runtime[n1]).isEqualTo(newer)
    }

    @Test
    fun `every fixed binder method maps to a capability and unknown names are ignored`() {
        for (toggle in RootToggle.entries) {
            for (method in toggle.getters + toggle.setters) {
                assertThat(RootBinderCapabilityOverrides.METHOD_CAPABILITIES).containsKey(method)
            }
        }
        assertThat(RootBinderCapabilityOverrides.capabilitiesOf(listOf("noSuchMethod"))).isEmpty()
    }

    @Test
    fun `a carrier privilege check that does not work withdraws the privilege list`() {
        val registry = CapabilityRegistry()
        val overrides = RootBinderCapabilityOverrides(registry)
        val privileges = CapabilityId("obs.carrier.privileges")

        overrides.apply(mapOf(RootBinderRequest.CARRIER_PRIVILEGE_CHECK to "api_missing"))

        assertThat(registry.inputs.runtime[privileges]?.outcome)
            .isEqualTo(ProbeOutcome.Failed(RootBinderCapabilityOverrides.REASON))

        overrides.apply(emptyMap())

        assertThat(registry.inputs.runtime).doesNotContainKey(privileges)
    }

    @Test
    fun `the root helper claims the carrier privilege list`() {
        val claim = RootBinderWiringModule.carrierPrivilegeControls()

        assertThat(claim).isInstanceOf(PortControls::class.java)
        assertThat(claim.id).isEqualTo(RootBinderWiringModule.CARRIER_PRIVILEGE_CONTROLS)
        assertThat(claim.capabilities).containsExactly(CapabilityId("obs.carrier.privileges"))
    }

    private companion object {
        const val PIPE_BYTES = 65_536
        const val JOIN_MS = 2_000L
        const val REQUESTS = 3
    }
}
