package dev.nightjar.mast.enforcement.mechanisms.module

import com.google.common.truth.Truth.assertThat
import kotlinx.coroutines.test.runTest
import org.junit.Test

class BootModuleChannelTest {
    private var lastScript = ""

    private fun channel(answer: (String) -> ShellRun?) = BootModuleChannel(
        shell = { script ->
            lastScript = script
            answer(script)
        },
        nextId = { 42L },
    )

    @Test
    fun `a status report is parsed with its fields`() = runTest {
        val reply = channel {
            ShellRun(0, "version=1\nid=42\nop=status\nresult=ok\ndetail=none\nbridge=present\noverlay=disabled\n")
        }.status()

        assertThat(reply).isEqualTo(
            ModuleReply.Report("ok", "none", mapOf("bridge" to "present", "overlay" to "disabled")),
        )
        assertThat((reply as ModuleReply.Report).ok).isTrue()
    }

    @Test
    fun `the script names only the fixed folders, the number and the op`() = runTest {
        channel { ShellRun(0, "") }.restore()

        assertThat(lastScript).contains("m='/data/adb/modules/nightjar_mast'")
        assertThat(lastScript).contains("'42' 'restore' > '/data/adb/nightjar-mast/requests/42.req'")
        assertThat(lastScript).contains("nj_request_run '/data/adb/nightjar-mast/requests/42.req'")
    }

    @Test
    fun `no root, no module and a disabled module are told apart`() = runTest {
        assertThat(channel { null }.status()).isEqualTo(ModuleReply.Unavailable(BootModuleChannel.NO_ROOT))
        assertThat(channel { ShellRun(3, "NJ_NO_MODULE\n") }.status())
            .isEqualTo(ModuleReply.Unavailable(BootModuleChannel.MODULE_ABSENT))
        assertThat(channel { ShellRun(4, "NJ_MODULE_DISABLED\n") }.status())
            .isEqualTo(ModuleReply.Unavailable(BootModuleChannel.MODULE_DISABLED))
        assertThat(channel { error("shell broke") }.status())
            .isEqualTo(ModuleReply.Unavailable(BootModuleChannel.NO_ROOT))
    }

    @Test
    fun `a report of another request or op is no report`() = runTest {
        assertThat(channel { ShellRun(0, "version=1\nid=41\nop=status\nresult=ok\n") }.status())
            .isEqualTo(ModuleReply.Unavailable(BootModuleChannel.NO_REPORT))
        assertThat(channel { ShellRun(0, "version=1\nid=42\nop=restore\nresult=ok\n") }.status())
            .isEqualTo(ModuleReply.Unavailable(BootModuleChannel.NO_REPORT))
        assertThat(channel { ShellRun(0, "version=1\nid=42\nop=status\n") }.status())
            .isEqualTo(ModuleReply.Unavailable(BootModuleChannel.NO_REPORT))
    }

    @Test
    fun `a firewall check sends its own op and reports a new watch`() = runTest {
        var script = ""
        val reply = channel {
            script = it
            ShellRun(0, "version=1\nid=42\nop=firewall_check\nresult=ok\ndetail=watch_started\n")
        }.firewallCheck()

        assertThat(script).contains("firewall_check")
        assertThat(reply).isEqualTo(ModuleReply.Report("ok", "watch_started", emptyMap()))
    }

    @Test
    fun `a refused restore keeps its detail`() = runTest {
        val reply = channel {
            ShellRun(0, "version=1\nid=42\nop=restore\nresult=failed\ndetail=no_restore_helper\n")
        }.restore() as ModuleReply.Report

        assertThat(reply.ok).isFalse()
        assertThat(reply.detail).isEqualTo("no_restore_helper")
    }
}
