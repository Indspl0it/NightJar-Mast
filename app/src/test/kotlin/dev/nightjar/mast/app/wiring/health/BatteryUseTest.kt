package dev.nightjar.mast.app.wiring.health

import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.bridge.launcher.BridgeLauncher
import org.junit.Test

class BatteryUseTest {

    /** The layout of `dumpsys batterystats` of Android 16, with synthetic numbers. */
    private fun dump(onBattery: String = "12h 0m 0s 0ms", capacity: Int = 6000, appMah: String = "30.0") = """
        Statistics since last charge:
          System starts: 0, currently on battery: true
          Estimated battery capacity: $capacity mAh
          Time on battery: $onBattery (100.0%) realtime, 11h 55m 0s 0ms (99.4%) uptime
          Time on battery screen off: 1h 0m 0s 0ms (8.5%) realtime

          Estimated power use (mAh):
            Capacity: $capacity, Computed drain: 164, actual drain: 164
            Screen: 40.0
            Uid 1000: 5.0 ( cpu=5.0 )
            UID u0a68: 30.5 fg: 13.7 (4m 57s 368ms) bg: 4.24 (2m 42s 121ms)
            UID u0a432: $appMah fg: 4.18 (2m 9s 221ms) bg: 1.79 (176ms)
    """.trimIndent()

    @Test
    fun theUidTagFollowsTheAndroidUserAndAppId() {
        assertThat(BatteryUseParser.uidTag(10432)).isEqualTo("u0a432")
        assertThat(BatteryUseParser.uidTag(1_010_432)).isEqualTo("u10a432")
        assertThat(BatteryUseParser.uidTag(1000)).isNull()
        assertThat(BatteryUseParser.uidTag(-1)).isNull()
    }

    @Test
    fun durationsAddUpAndABadPartGivesNull() {
        assertThat(BatteryUseParser.durationMs("1d 2h 15m 3s 390ms"))
            .isEqualTo(((24L + 2L) * 60L + 15L) * 60_000L + 3_390L)
        assertThat(BatteryUseParser.durationMs("15m 0s 390ms")).isEqualTo(900_390L)
        assertThat(BatteryUseParser.durationMs("soon")).isNull()
        assertThat(BatteryUseParser.durationMs("")).isNull()
    }

    @Test
    fun theUseIsTheShareOfTheCapacityScaledToADay() {
        // 30 mAh of 6000 mAh is 0.5 percent in 12 hours, so 1.0 percent per day.
        val percent = BatteryUseParser.percentPerDay(dump(), "u0a432")

        assertThat(percent).isWithin(1e-9).of(1.0)
    }

    @Test
    fun anAppThatTheListLeavesOutReadsZero() {
        assertThat(BatteryUseParser.percentPerDay(dump(), "u0a999")).isEqualTo(0.0)
    }

    @Test
    fun aShortTimeOnBatteryGivesNoRate() {
        assertThat(BatteryUseParser.percentPerDay(dump(onBattery = "5m 0s 0ms"), "u0a432")).isNull()
    }

    @Test
    fun aDumpWithoutThePowerSectionOrAnErrorGivesNull() {
        assertThat(BatteryUseParser.percentPerDay("Permission Denial: can't dump batterystats", "u0a432")).isNull()
        assertThat(BatteryUseParser.percentPerDay("", "u0a432")).isNull()
    }

    private class FakeShell(private val result: BridgeLauncher.ShellResult?) : BridgeLauncher.RootShell {
        var script: String? = null

        override fun run(script: String, timeoutMs: Long): BridgeLauncher.ShellResult {
            this.script = script
            return result ?: error("no shell")
        }
    }

    @Test
    fun theRootReadRunsOneReadOnlyDumpAndParsesIt() {
        val shell = FakeShell(BridgeLauncher.ShellResult(0, dump()))

        val percent = RootBatteryUse(shell, uid = 10432).percentPerDay()

        assertThat(percent).isWithin(1e-9).of(1.0)
        assertThat(shell.script).contains("dumpsys batterystats --charged")
        assertThat(shell.script).contains("Uid u0a432:")
        assertThat(shell.script).contains("head -n")
    }

    @Test
    fun aShellThatFailsOrIsNotRootGivesNull() {
        assertThat(RootBatteryUse(FakeShell(BridgeLauncher.ShellResult(-1, "")), 10432).percentPerDay()).isNull()
        assertThat(RootBatteryUse(FakeShell(BridgeLauncher.ShellResult(1, dump())), 10432).percentPerDay()).isNull()
        assertThat(RootBatteryUse(FakeShell(null), 10432).percentPerDay()).isNull()
        assertThat(RootBatteryUse(FakeShell(BridgeLauncher.ShellResult(0, dump())), 1000).percentPerDay()).isNull()
    }

    /** The lines that the real `--charged` dump has: `Uid` with a small `id`, and a smearing tail. */
    private val realDump = """
        Statistics since last charge:
          System starts: 0, currently on battery: true
          Estimated battery capacity: 6000 mAh
          Time on battery: 19h 3m 1s 123ms (99.9%) realtime, 18h 50m 0s 0ms (98.7%) uptime
          Time on battery screen off: 14h 0m 0s 0ms (73.4%) realtime

          Estimated power use (mAh):
            Capacity: 6000, Computed drain: 410, actual drain: 400-420
            Screen: 120.0 Excluded from smearing
            Uid 1000: 25.0 ( cpu=25.0 ) Including smearing: 31.2 ( proportional=6.2 )
            Uid u0a432: 9.5 ( cpu=9.5 ) Including smearing: 11.0 ( proportional=1.5 )
    """.trimIndent()

    @Test
    fun theRealUidSpellingGivesARate() {
        val percent = BatteryUseParser.percentPerDay(realDump, "u0a432")

        // 9.5 / 6000 = 0.158 percent in 19.05 hours, so about 0.2 percent per day.
        assertThat(percent).isWithin(0.01).of(0.1994)
    }

    @Test
    fun eachFailureHasItsReason() {
        assertThat(BatteryUseParser.read("", "u0a432"))
            .isEqualTo(BatteryUseParser.Reading.None(BatteryUseParser.Failure.NO_POWER_SECTION))
        assertThat(BatteryUseParser.read("Estimated power use (mAh):\n  Screen: 1.0", "u0a432"))
            .isEqualTo(BatteryUseParser.Reading.None(BatteryUseParser.Failure.NO_CAPACITY))
        assertThat(BatteryUseParser.read("Estimated power use (mAh):\n  Capacity: 6000, x", "u0a432"))
            .isEqualTo(BatteryUseParser.Reading.None(BatteryUseParser.Failure.NO_TIME_ON_BATTERY))
        assertThat(BatteryUseParser.read(dump(onBattery = "2m 0s 0ms"), "u0a432"))
            .isEqualTo(BatteryUseParser.Reading.None(BatteryUseParser.Failure.TOO_SHORT_ON_BATTERY))
    }

    @Test
    fun theScriptNamesOnlyTheNeededLinesAndEndsInANewline() {
        val script = RootBatteryUse.script("u0a432")

        assertThat(script).startsWith("dumpsys batterystats --charged")
        assertThat(script).endsWith("\n")
        assertThat(script).doesNotContain("rm ")
    }

    @Test
    fun theRealLabLinesGiveARate() {
        val lab = """
          Estimated battery capacity: 6000 mAh
          Time on battery: 19h 48m 30s 480ms (89.7%) realtime, 15h 13m 18s 34ms (76.8%) uptime
          Estimated power use (mAh):
            Capacity: 6000, Computed drain: 175, actual drain: 175
            UID u0a170: 60.5 fg: 29.8 (11m 33s 905ms) bg: 2.05 fgs: 3.53 (1m 0s 18ms) cached: 0.273
        """.trimIndent()

        // 60.5 mAh of 6000 is 1.008 percent in 19.81 hours, so about 1.22 percent per day.
        assertThat(BatteryUseParser.percentPerDay(lab, "u0a170")).isWithin(0.01).of(1.221)
    }
}
