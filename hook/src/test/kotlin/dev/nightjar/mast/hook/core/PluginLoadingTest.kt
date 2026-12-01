package dev.nightjar.mast.hook.core

import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.hook.entry.HookScope
import org.junit.Test

/** Plug-ins load only in their own process and only when they match the device and API level. */
class PluginLoadingTest {

    private val h = Harness()

    @Test
    fun startsOnlyPluginsWhoseProcessAndMatchAreTrue() {
        val matching = TestPlugin("phone_match")
        val notMatching = TestPlugin("phone_no_match", match = { _, _ -> false })
        val otherProcess = TestPlugin("system_only", scope = HookScope.SYSTEM)

        h.start(matching, notMatching, otherProcess)

        assertThat(matching.installCount).isEqualTo(1)
        assertThat(notMatching.installCount).isEqualTo(0)
        assertThat(otherProcess.installCount).isEqualTo(0)
        assertThat(h.reporter.of<HookReport.Installed>().map { it.hookId }).containsExactly("phone_match")
    }

    @Test
    fun matchReceivesTheDeviceAndApiLevel() {
        var seen: Pair<DeviceInfo, Int>? = null
        h.start(TestPlugin("probe", match = { d, api -> seen = d to api; true }))

        assertThat(seen).isEqualTo(TEST_DEVICE to TEST_API)
    }

    @Test
    fun apiLevelGateKeepsANewerPluginOut() {
        val needsNewer = TestPlugin("needs_newer", match = { _, api -> api >= TEST_API + 1 })

        h.start(needsNewer)

        assertThat(needsNewer.installCount).isEqualTo(0)
    }

    @Test
    fun optionalScopeLoadsOnlyItsOwnPlugins() {
        val phone = TestPlugin("phone_hook")
        val esim = TestPlugin("esim_hook", scope = HookScope.LPA)

        h.start(phone, esim, packageName = "com.google.android.euicc")

        assertThat(esim.installCount).isEqualTo(1)
        assertThat(phone.installCount).isEqualTo(0)
    }

    @Test
    fun packageOutsideEveryScopeStartsNothing() {
        val plugin = TestPlugin("phone_hook")

        h.start(plugin, packageName = "com.example.other")

        assertThat(plugin.installCount).isEqualTo(0)
        assertThat(h.reporter.reports).isEmpty()
    }

    @Test
    fun secondStartForTheSamePackageDoesNothing() {
        val plugin = TestPlugin("phone_hook")

        h.start(plugin)
        h.start(plugin)

        assertThat(plugin.installCount).isEqualTo(1)
    }

    @Test
    fun invalidIdIsSkippedAndReported() {
        val bad = TestPlugin("Bad-Id")

        h.start(bad)

        assertThat(bad.installCount).isEqualTo(0)
        assertThat(h.reporter.of<HookReport.Skipped>().single().reason).isEqualTo("invalid id")
    }

    @Test
    fun emptyAndOverlongIdsAreInvalid() {
        assertThat(HookPlugin.ID_PATTERN.matches("")).isFalse()
        assertThat(HookPlugin.ID_PATTERN.matches("a".repeat(65))).isFalse()
        assertThat(HookPlugin.ID_PATTERN.matches("a".repeat(64))).isTrue()
        assertThat(HookPlugin.ID_PATTERN.matches("oplus_keylog")).isTrue()
        assertThat(HookPlugin.ID_PATTERN.matches("1starts_with_digit")).isFalse()
    }

    @Test
    fun duplicateIdLoadsOnlyTheFirstPlugin() {
        val first = TestPlugin("same_id")
        val second = TestPlugin("same_id")

        h.start(first, second)

        assertThat(first.installCount).isEqualTo(1)
        assertThat(second.installCount).isEqualTo(0)
        assertThat(h.reporter.of<HookReport.Skipped>().single()).isEqualTo(HookReport.Skipped("same_id", "duplicate id"))
    }

    @Test
    fun pluginWhoseCreationThrowsIsReportedAndOthersStillLoad() {
        val good = TestPlugin("good_hook")
        val entries = listOf(
            HookPluginEntry("dev.example.Broken") { throw IllegalStateException("boom") },
            entry(good),
        )

        h.runtime.start(PHONE, javaClass.classLoader!!, entries)

        assertThat(good.installCount).isEqualTo(1)
        assertThat(h.reporter.of<HookReport.Skipped>().single())
            .isEqualTo(HookReport.Skipped("dev.example.Broken", "create failed: IllegalStateException"))
    }

    @Test
    fun matchThatThrowsCountsAsNoMatchAndIsReported() {
        val throwing = TestPlugin("throws_in_match", match = { _, _ -> throw LinkageError("missing class") })
        val good = TestPlugin("good_hook")

        h.start(throwing, good)

        assertThat(throwing.installCount).isEqualTo(0)
        assertThat(good.installCount).isEqualTo(1)
        assertThat(h.reporter.of<HookReport.Skipped>().single().reason).isEqualTo("check failed: LinkageError")
    }

    @Test
    fun installThatThrowsIsCountedAndTheNextPluginStillLoads() {
        val throwing = TestPlugin("throws_in_install", onInstall = { _, _ -> throw NoSuchFieldError("gone") })
        val good = TestPlugin("good_hook")

        h.start(throwing, good)

        assertThat(good.installCount).isEqualTo(1)
        assertThat(h.runtime.stateOf("throws_in_install")!!.totalFailures).isEqualTo(1)
        assertThat(h.reporter.of<HookReport.Failed>().single())
            .isEqualTo(HookReport.Failed("throws_in_install", "install", "NoSuchFieldError", 1))
    }

    @Test
    fun emptyIndexStartsNothingAndDoesNotThrow() {
        h.runtime.start(PHONE, javaClass.classLoader!!, emptyList())

        assertThat(h.reporter.reports).isEmpty()
    }

    @Test
    fun installedReportCountsHooks() {
        h.start(
            TestPlugin("two_hooks", onInstall = { _, sink ->
                sink.safeHook(DIAL, callback())
                sink.safeHook(FAIL, callback())
            }),
        )

        assertThat(h.reporter.of<HookReport.Installed>().single()).isEqualTo(HookReport.Installed("two_hooks", 2, 0))
    }

    @Test
    fun generatedIndexNameMatchesTheEntryContract() {
        assertThat(GENERATED_INDEX_CLASS).isEqualTo(dev.nightjar.mast.hook.entry.IndexLauncher.INDEX_CLASS)
    }
}
