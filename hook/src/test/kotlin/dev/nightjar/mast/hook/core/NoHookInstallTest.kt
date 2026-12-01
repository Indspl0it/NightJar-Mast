package dev.nightjar.mast.hook.core

import com.google.common.truth.Truth.assertThat
import org.junit.Test

/** A plug-in that hooked nothing and named no missing target did nothing: it must not look healthy. */
class NoHookInstallTest {
    private val h = Harness()

    @Test
    fun anInstallWithNoHookAndNoMissingTargetIsReportedUnresolved() {
        h.start(TestPlugin("silent_hook", needsNoHook = false))

        val unresolved = h.reporter.of<HookReport.Unresolved>().single()
        assertThat(unresolved.hookId).isEqualTo("silent_hook")
        assertThat(unresolved.reason).isEqualTo("no hook was installed and no target was named")
        assertThat(h.reporter.of<HookReport.Installed>().single()).isEqualTo(HookReport.Installed("silent_hook", 0, 1))
    }

    @Test
    fun aCommandOnlyPluginIsNotReported() {
        h.start(TestPlugin("command_only", needsNoHook = true))

        assertThat(h.reporter.of<HookReport.Unresolved>()).isEmpty()
        assertThat(h.reporter.of<HookReport.Installed>().single()).isEqualTo(HookReport.Installed("command_only", 0, 0))
    }

    @Test
    fun aPluginWithAHookIsNotReported() {
        h.start(TestPlugin("hooked", needsNoHook = false, onInstall = { _, sink -> sink.safeHook(DIAL, callback()) }))

        assertThat(h.reporter.of<HookReport.Unresolved>()).isEmpty()
        assertThat(h.reporter.of<HookReport.Hooked>().single().hookId).isEqualTo("hooked")
    }

    @Test
    fun aPluginWithOnlyAMissingTargetIsNotReportedTwice() {
        h.start(
            TestPlugin(
                "missing",
                needsNoHook = false,
                onInstall = { _, sink -> sink.markUnresolved("A#m", "ClassNotFoundException") },
            ),
        )

        assertThat(h.reporter.of<HookReport.Unresolved>()).hasSize(1)
    }

    @Test
    fun aPluginThatThrowsOnNeedsNoHookCountsAsNeedingAHook() {
        val plugin = object : HookPlugin by TestPlugin("odd_hook") {
            override val needsNoHook: Boolean get() = error("broken")
        }

        h.start(plugin)

        assertThat(h.reporter.of<HookReport.Unresolved>()).hasSize(1)
    }
}
