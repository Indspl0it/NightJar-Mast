package dev.nightjar.mast.hook.lint

import dev.nightjar.mast.hook.lint.PayloadIsolationRule.Kind
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PayloadIsolationRuleTest {
    @Test
    fun hiltAndInjectionPackagesAreForbidden() {
        listOf(
            "dagger.Module",
            "dagger.hilt.android.AndroidEntryPoint",
            "dagger.hilt.android",
            "javax.inject.Inject",
            "jakarta.inject.Singleton",
            "hilt_aggregated_deps._dev_nightjar_mast_App",
            "androidx.hilt.work.HiltWorker",
            "androidx.hilt.navigation.compose.hiltViewModel",
        ).forEach { assertEquals(it, Kind.HILT, PayloadIsolationRule.violation(it)) }
    }

    @Test
    fun everyComposePackageIsForbidden() {
        listOf(
            "androidx.compose.runtime.Composable",
            "androidx.compose.ui.graphics.Color",
            "androidx.activity.compose.setContent",
            "androidx.lifecycle.compose.collectAsStateWithLifecycle",
            "org.jetbrains.compose.resources.stringResource",
            "androidx.compose",
        ).forEach { assertEquals(it, Kind.COMPOSE, PayloadIsolationRule.violation(it)) }
    }

    @Test
    fun coreModulesAreForbidden() {
        assertEquals(Kind.CORE_API, PayloadIsolationRule.violation("dev.nightjar.mast.core.api.EventBus"))
        assertEquals(Kind.CORE_API, PayloadIsolationRule.violation("dev.nightjar.mast.core.api.ui.Route"))
        listOf(
            "context",
            "detection",
            "baseline",
            "correlation",
            "policy",
            "enforcement",
            "alerts",
            "recorder",
            "store",
        ).forEach {
            val name = "dev.nightjar.mast.$it.Sample"
            assertEquals(name, Kind.CORE_RUNTIME, PayloadIsolationRule.violation(name))
        }
    }

    @Test
    fun theAppModuleIsForbidden() {
        listOf(
            "dev.nightjar.mast.app.MastApplication",
            "dev.nightjar.mast.R",
            "dev.nightjar.mast.BuildConfig.DEBUG",
            "dev.nightjar.mast",
        ).forEach { assertEquals(it, Kind.APP, PayloadIsolationRule.violation(it)) }
    }

    @Test
    fun everyOtherNightjarModuleIsForbidden() {
        listOf(
            "dev.nightjar.mast.backend.bridgeclient.BridgeClient",
            "dev.nightjar.mast.oem.oplus.OplusBackend",
            "dev.nightjar.mast.ui.design.NjMastTheme",
            "dev.nightjar.mast.downloader.Downloader",
            "dev.nightjar.mast.dal.registry.ProviderRegistry",
            "dev.nightjar.mast.hook.ksp.HookIndexProcessor",
            "dev.nightjar.mast.hook.lint.PayloadIsolationRule",
            "dev.nightjar.mast.hookextra.Helper",
            "dev.nightjar.mast.contractx.Helper",
            "dev.nightjar.mast.futuremodule.Anything",
        ).forEach { assertEquals(it, Kind.OTHER_MODULE, PayloadIsolationRule.violation(it)) }
    }

    @Test
    fun stubProjectMarkerPackagesAreReportedButTheirPlatformPackagesPass() {
        listOf(
            "dev.nightjar.mast.hiddenapistubs.ModuleMarker",
            "dev.nightjar.mast.xposedstubs.ModuleMarker",
        ).forEach { assertEquals(it, Kind.OTHER_MODULE, PayloadIsolationRule.violation(it)) }
        listOf(
            "com.android.internal.telephony.GsmCdmaPhone",
            "com.android.server.location.gnss.GnssVisibilityControl",
            "de.robv.android.xposed.callbacks.XC_LoadPackage",
        ).forEach { assertNull(it, PayloadIsolationRule.violation(it)) }
    }

    @Test
    fun theAllowedModulesAndThirdPartyCodePass() {
        listOf(
            "dev.nightjar.mast.hook.core.HookPlugin",
            "dev.nightjar.mast.hook.entry.ModuleEntry",
            "dev.nightjar.mast.hook.payload.Collector",
            "dev.nightjar.mast.hook",
            "dev.nightjar.mast.hook.R",
            "dev.nightjar.mast.contract.ipc.IpcConstants",
            "nightjar.contract.v1.NormalizedEvent",
            "dev.nightjar.mast.dal.api.capability.CapabilityIds",
            "de.robv.android.xposed.XposedHelpers",
            "com.android.internal.telephony.Phone",
            "android.telephony.TelephonyManager",
            "com.squareup.wire.Message",
            "kotlin.collections.List",
            "java.util.concurrent.Executors",
            "androidx.annotation.Keep",
        ).forEach { assertNull(it, PayloadIsolationRule.violation(it)) }
    }

    @Test
    fun similarLookingNamesAreNotConfused() {
        assertNull(PayloadIsolationRule.violation("dev.nightjar.mastx.Foo"))
        assertNull(PayloadIsolationRule.violation("daggerx.Foo"))
        assertNull(PayloadIsolationRule.violation("javax.injector.Foo"))
        assertNull(PayloadIsolationRule.violation("com.example.composer.Score"))
        assertNull(PayloadIsolationRule.violation("dev"))
        assertNull(PayloadIsolationRule.violation("dev.nightjar"))
    }

    @Test
    fun namesAreNormalizedBeforeTheCheck() {
        listOf(
            "dev.nightjar.mast.`detection`.Detector",
            "dev . nightjar . mast . detection . Detector",
            "dev.nightjar.mast.detection.Box<kotlin.Int>?",
            "dev.nightjar.mast.detection.Detector[]",
        ).forEach { assertEquals(it, Kind.CORE_RUNTIME, PayloadIsolationRule.violation(it)) }
        assertEquals(Kind.HILT, PayloadIsolationRule.violation("dagger.hilt.*"))
        assertEquals(Kind.HILT, PayloadIsolationRule.violation("  dagger.Module\n"))
    }

    @Test
    fun emptyAndBlankNamesPass() {
        assertNull(PayloadIsolationRule.violation(""))
        assertNull(PayloadIsolationRule.violation("   "))
        assertNull(PayloadIsolationRule.violation("*"))
    }

    @Test
    fun isolatedPackagesIncludeEveryPackageBelowThem() {
        assertTrue(PayloadIsolationRule.isIsolatedPackage("dev.nightjar.mast.hook.payload"))
        assertTrue(PayloadIsolationRule.isIsolatedPackage("dev.nightjar.mast.hook.payload.cb"))
        assertTrue(PayloadIsolationRule.isIsolatedPackage("dev.nightjar.mast.hook.plugins"))
        assertTrue(PayloadIsolationRule.isIsolatedPackage("dev.nightjar.mast.hook.plugins.oplus.keylog"))
        assertFalse(PayloadIsolationRule.isIsolatedPackage("dev.nightjar.mast.hook.core"))
        assertFalse(PayloadIsolationRule.isIsolatedPackage("dev.nightjar.mast.hook.entry"))
        assertFalse(PayloadIsolationRule.isIsolatedPackage("dev.nightjar.mast.hook.payloadx"))
        assertFalse(PayloadIsolationRule.isIsolatedPackage("dev.nightjar.mast.hook"))
        assertFalse(PayloadIsolationRule.isIsolatedPackage(""))
    }

    @Test
    fun isolatedFoldersMatchOnEveryOperatingSystem() {
        val unix = "/repo/hook/src/main/kotlin/dev/nightjar/mast/hook"
        val windows = "C:\\repo\\hook\\src\\main\\java\\dev\\nightjar\\mast\\hook"
        assertTrue(PayloadIsolationRule.isIsolatedPath("$unix/payload/A.kt"))
        assertTrue(PayloadIsolationRule.isIsolatedPath("$windows\\plugins\\x\\B.java"))
        assertFalse(PayloadIsolationRule.isIsolatedPath("$unix/core/C.kt"))
        assertFalse(PayloadIsolationRule.isIsolatedPath("$unix/payloadx/D.kt"))
        assertFalse(PayloadIsolationRule.isIsolatedPath("$windows\\entry\\E.kt"))
        assertFalse(PayloadIsolationRule.isIsolatedPath(""))
    }

    @Test
    fun testSourceSetsAreRecognizedByPath() {
        val pkg = "dev/nightjar/mast/hook/payload/A.kt"
        listOf(
            "/repo/hook/src/test/kotlin/$pkg",
            "/repo/hook/src/androidTest/kotlin/$pkg",
            "/repo/hook/src/testFixtures/kotlin/$pkg",
            "/repo/hook/src/testDebug/kotlin/$pkg",
            "/repo/hook/src/androidTestRelease/java/$pkg",
            "C:\\repo\\hook\\src\\test\\kotlin\\dev\\nightjar\\mast\\hook\\payload\\A.kt",
        ).forEach { assertTrue(it, PayloadIsolationRule.isTestSourcePath(it)) }
        listOf(
            "/repo/hook/src/main/kotlin/$pkg",
            "/repo/hook/src/debug/kotlin/$pkg",
            "/repo/hook/src/tester/kotlin/$pkg",
            "/repo/hook/src/testing/kotlin/$pkg",
            // A checkout inside a folder named src/test must not hide the main sources.
            "/home/me/src/test/NightJar-Mast/hook/src/main/kotlin/$pkg",
            "/x/src/test/repo/hook/src/main/kotlin/$pkg",
            // A package folder named src/test below a main source root is still main code.
            "/repo/hook/src/main/kotlin/dev/nightjar/mast/hook/payload/src/test/Leak.kt",
            "/repo/hook/src/main/kotlin/dev/nightjar/mast/hook/payload/src/test/kotlin/Leak.kt",
            "C:\\repo\\hook\\src\\main\\java\\dev\\nightjar\\mast\\hook\\payload\\src\\test\\java\\Leak.java",
            "/repo/hook/$pkg",
            "/repo/hook/src/test/$pkg",
            "",
        ).forEach { assertFalse(it, PayloadIsolationRule.isTestSourcePath(it)) }
    }

    @Test
    fun theMessageNamesTheClassTheReasonAndTheAllowedModules() {
        val message = PayloadIsolationRule.message("dev.nightjar.mast.`detection`.Detector", Kind.CORE_RUNTIME)
        assertTrue(message, message.contains("dev.nightjar.mast.detection.Detector"))
        assertTrue(message, message.contains(":core runtime module"))
        assertTrue(message, message.contains(":contract"))
        assertTrue(message, message.contains(":dal:api"))
        Kind.entries.forEach { kind ->
            assertTrue(kind.name, PayloadIsolationRule.message("x.Y", kind).isNotBlank())
        }
    }
}
