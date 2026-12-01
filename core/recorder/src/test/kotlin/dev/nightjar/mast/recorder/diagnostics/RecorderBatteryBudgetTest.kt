package dev.nightjar.mast.recorder.diagnostics

import com.google.common.truth.Truth.assertThat
import org.junit.Test
import java.io.File

/**
 * The battery budget of the recorder: the power rules, checked on the sources, and the A/B result
 * file `src/androidTest/resources/battery-baseline.json`.
 *
 * Budget: the recorder costs at most 0.3 percentage points of battery per day, without location.
 * The location sampler cost is kept apart. The recorder holds no wakelock, its periodic work uses
 * WorkManager or bus-driven coroutines, and its database writes are batched (at most 1 s a batch).
 *
 * ## A/B procedure
 *
 * Use a debug build (the A/B toggle works only when the app is debuggable) on a lab phone or the
 * reference phone. Use the same SIMs, place, charger habits and screen use for each run. Do not
 * change any phone setting for the runs.
 *
 * 1. Find the package and the app uid:
 *    `adb shell pm list packages -U | grep nightjar`
 * 2. Set the mode of the run. Modes: `OFF` (no recorder), `NO_LOCATION`, `FULL`:
 *    `adb shell am broadcast -a dev.nightjar.mast.debug.RECORDER_AB_MODE --es mode OFF -p <package>`
 *    The mode stays after an app restart. Monitoring must be on in the app settings.
 * 3. Charge to 100 %, then reset the counters:
 *    `adb shell dumpsys batterystats --reset`
 * 4. Disconnect USB. Use the phone normally for 24 h. Do not charge.
 * 5. Connect USB and read the counters at once:
 *    `adb shell dumpsys batterystats --charged <package> > run-<mode>.txt`
 *    `adb shell dumpsys batterystats --checkin > run-<mode>.checkin.txt`
 *    `adb shell dumpsys battery | grep level`
 * 6. From `run-<mode>.txt` record:
 *    - the battery level drop since the reset, in percentage points, scaled to 24 h;
 *    - the `Estimated power use (mAh)` line of the app uid;
 *    - the `Wake lock` lines of the app uid. There must be none (the no-wakelock rule on the
 *      device). WorkManager jobs show as `Job` lines of the uid: the rollup runs about every 15 min;
 *    - the `Wifi`, `Mobile radio` and `GPS` times of the app uid.
 * 7. Do each mode two times, in the order OFF, NO_LOCATION, FULL, then FULL, NO_LOCATION, OFF, to
 *    cancel a slow drift. Use the mean of the two runs of a mode.
 * 8. Results:
 *    - recorder cost without location = drop(NO_LOCATION) - drop(OFF), at most 0.3;
 *    - location sampler cost = drop(FULL) - drop(NO_LOCATION).
 *    Write both values, the device, the build and each run into `battery-baseline.json`, and set
 *    `ab_runs.verdict` to `met` or `not_met`. Set the mode back to `FULL` at the end.
 *
 * The reset clears only the battery counters, not a setting. Remove the run text files after the
 * results are in the file: they hold the package list of the phone.
 */
class RecorderBatteryBudgetTest {
    private val sources = File("src/main/kotlin/dev/nightjar/mast/recorder")
    private val manifest = File("src/main/AndroidManifest.xml")
    private val baseline = File("src/androidTest/resources/battery-baseline.json")

    private fun kotlinSources(): Map<String, String> {
        assertThat(sources.isDirectory).isTrue()
        return sources.walkTopDown()
            .filter { it.isFile && it.extension == "kt" }
            .associate { it.relativeTo(sources).invariantSeparatorsPath to it.readText() }
    }

    @Test
    fun theRecorderHoldsNoWakelockAndSetsNoAlarm() {
        val banned = Regex("""WakeLock|newWakeLock|AlarmManager|java\.util\.Timer|\bTimer\(|Handler\(|postDelayed""")
        val hits = kotlinSources().filterValues { banned.containsMatchIn(it) }.keys
        assertThat(hits).isEmpty()
        assertThat(manifest.readText()).doesNotContain("WAKE_LOCK")
    }

    /**
     * The recorder has no coroutine timer loop: everything waits for an event. A new `delay` call
     * fails this test, so `battery-baseline.json` (power_rules.periodic_work) stays true.
     */
    @Test
    fun theRecorderHasNoTimerLoop() {
        val delayCall = Regex("""\bdelay\(""")
        val loops = kotlinSources()
            .mapValues { (_, text) -> delayCall.findAll(text).count() }
            .filterValues { it > 0 }
        assertThat(loops).isEmpty()
        val listed = Regex(""""component":\s*"""").findAll(baseline.readText()).count()
        assertThat(listed).isEqualTo(TIMER_LOOPS)
        assertThat(verdict("periodic_work")).isEqualTo("met")
    }

    @Test
    fun theBaselineNeverCountsAMissingValueAsAPass() {
        val text = baseline.readText()
        val recorder = number(text, "recorder_cost_pp_per_day_excluding_location")
        val location = number(text, "location_cost_pp_per_day")
        val budget = number(text, "budget_pp_per_day")
        assertThat(budget).isEqualTo(BUDGET_PP)

        when (verdict("ab_runs")) {
            "met" -> {
                assertThat(recorder).isNotNull()
                assertThat(location).isNotNull()
                assertThat(recorder!!).isAtMost(BUDGET_PP)
            }
            "not_met" -> {
                assertThat(recorder).isNotNull()
                assertThat(location).isNotNull()
                assertThat(recorder!!).isGreaterThan(BUDGET_PP)
            }
            "not_measured" -> {
                assertThat(recorder).isNull()
                assertThat(location).isNull()
            }
            else -> error("Unknown A/B verdict")
        }
        assertThat(verdict("device_check")).isAnyOf("met", "not_met", "not_measured")
        assertThat(verdict("no_wakelock")).isEqualTo("met")
        assertThat(verdict("batched_writes")).isEqualTo("met")
    }

    /** The value of `"verdict"` in the object named [section]. */
    private fun verdict(section: String): String? =
        Regex(""""$section":\s*\{[^{}]*?"verdict":\s*"([a-z_]+)"""")
            .find(baseline.readText())?.groupValues?.getOrNull(1)

    /** The number of [key], or null when it is `null`. A missing key fails. */
    private fun number(text: String, key: String): Double? {
        val match = Regex(""""$key":\s*(null|-?[0-9]+(?:\.[0-9]+)?)""").find(text)
        assertThat(match).isNotNull()
        val value = match!!.groupValues[1]
        return if (value == "null") null else value.toDouble()
    }

    private companion object {
        const val BUDGET_PP = 0.3
        const val TIMER_LOOPS = 0
    }
}
