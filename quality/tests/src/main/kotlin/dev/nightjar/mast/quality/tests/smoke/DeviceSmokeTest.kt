package dev.nightjar.mast.quality.tests.smoke

import android.os.SystemClock
import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.nightjar.mast.quality.levels.DeviceSmoke
import org.junit.Assert.fail
import org.junit.Test
import org.junit.runner.RunWith

/**
 * The read-only smoke suite for a device with a supported profile.
 *
 * It checks, in order, and reports every result (see [SmokeReporter]), also after a failure:
 * 1. The app starts and shows its own screens (no app lock cover, onboarding finished).
 * 2. The bridge process starts within [BRIDGE_WAIT_MS].
 * 3. Hello: the app's monitoring service is connected. Health leaves "not available".
 * 4. The first event batch arrives within the event wait (30 s by default) of the app start:
 *    Health shows that the app reads modem data live.
 * 5. The probe assigns the expected tier.
 * 6. Every screen that a link or a row reaches renders its own text.
 * 7. No crash of the app or the bridge, and no restart of either, during the soak (10 min by default).
 * 8. No write: at the end, the restore list of the app is empty.
 *
 * The bridge accepts only the app as a client, so checks 3 and 4 read the app's own monitoring
 * state on the Health screen. That proves the whole path: bridge, Hello, events, app.
 *
 * Read-only on every device, also a personal phone: it opens screens and reads text. It never
 * presses an action, never presses the restore button, and changes no setting. A check that
 * cannot judge reports "not judged", and the test fails: a missing answer never reads as a pass.
 *
 * Run through `quality/host/smoke/run_smoke.py`, which passes the screen texts and writes the report.
 */
@RunWith(AndroidJUnit4::class)
class DeviceSmokeTest {

    @DeviceSmoke
    @Test
    fun smokeSuite() {
        val args = SmokeArgs.load()
        val screen = AppScreen(args)
        val results = ArrayList<SmokeResult>()
        val mark = SmokeDevice.clockMark()
        val startedAt = SystemClock.elapsedRealtime()

        fun record(check: SmokeCheck, block: () -> SmokeResult) {
            val result = try {
                block()
            } catch (e: Exception) {
                SmokeResult(check, SmokeOutcome.FAIL, "Check stopped: ${e.javaClass.simpleName}: ${e.message}")
            }
            results += result
            SmokeReporter.report(result)
        }

        record(SmokeCheck.APP_START) { checkAppStart(screen) }
        val appPids = SmokeDevice.pidsOf(SmokeDevice.APP_PACKAGE)
        record(SmokeCheck.BRIDGE_STARTED) { checkBridge() }
        val bridgePids = SmokeDevice.pidsOf(SmokeDevice.BRIDGE_PROCESS)
        val eventDeadline = startedAt + args.eventWaitSeconds * 1_000L
        record(SmokeCheck.HELLO) { checkHello(screen, eventDeadline) }
        record(SmokeCheck.FIRST_EVENT_BATCH) { checkFirstEvents(screen, args, eventDeadline) }
        record(SmokeCheck.TIER) { checkTier(args) }
        record(SmokeCheck.SCREENS) { checkScreens(screen) }
        record(SmokeCheck.NO_CRASH) { checkNoCrash(args, mark, appPids, bridgePids) }
        record(SmokeCheck.NO_WRITE) { checkNoWrite() }

        val notPassed = results.filter { it.outcome != SmokeOutcome.PASS }
        if (notPassed.isNotEmpty()) {
            fail(notPassed.joinToString("; ") { "${it.check.wire} ${it.outcome.wire}: ${it.detail}" })
        }
    }

    private fun checkAppStart(screen: AppScreen): SmokeResult {
        SmokeDevice.startApp()
        if (!screen.awaitApp(APP_WAIT_MS)) return failed(SmokeCheck.APP_START, "The app window did not come to the front.")
        return when (screen.firstOf(listOf("app_lock_title", "welcome_headline"), COVER_WAIT_MS)) {
            "app_lock_title" -> failed(SmokeCheck.APP_START, "The app lock cover is shown. Turn the app lock off on the test device.")
            "welcome_headline" -> failed(SmokeCheck.APP_START, "Onboarding is not finished on this device.")
            else -> passed(SmokeCheck.APP_START, "The app is in front.")
        }
    }

    private fun checkBridge(): SmokeResult {
        val deadline = SystemClock.elapsedRealtime() + BRIDGE_WAIT_MS
        while (SystemClock.elapsedRealtime() < deadline) {
            if (SmokeDevice.pidsOf(SmokeDevice.BRIDGE_PROCESS).isNotEmpty()) {
                return passed(SmokeCheck.BRIDGE_STARTED, "The bridge process runs.")
            }
            SystemClock.sleep(POLL_MS)
        }
        return failed(SmokeCheck.BRIDGE_STARTED, "No bridge process within ${BRIDGE_WAIT_MS / 1_000} s.")
    }

    private fun checkHello(screen: AppScreen, deadline: Long): SmokeResult {
        SmokeDevice.openLink(HEALTH_LINK)
        val connected = listOf("health_headline_healthy", "health_headline_degraded", "health_headline_starting")
        val wait = (deadline - SystemClock.elapsedRealtime()).coerceAtLeast(MIN_WAIT_MS)
        val seen = screen.firstOf(connected, wait)
        if (seen != null) return passed(SmokeCheck.HELLO, "The app is connected to the monitoring service ($seen).")
        return when {
            screen.showsNow("health_headline_not_watching") ->
                failed(SmokeCheck.HELLO, "Monitoring is off on this device. Turn it on before the run.")
            screen.showsNow("health_headline_not_available") || screen.showsNow("health_headline_unknown") ->
                failed(SmokeCheck.HELLO, "The app did not connect to the bridge in time.")
            else -> SmokeResult(SmokeCheck.HELLO, SmokeOutcome.NOT_JUDGED, "The Health headline was not found.")
        }
    }

    private fun checkFirstEvents(screen: AppScreen, args: SmokeArgs, deadline: Long): SmokeResult {
        val wait = (deadline - SystemClock.elapsedRealtime()).coerceAtLeast(MIN_WAIT_MS)
        val live = screen.firstOf(listOf("health_modem_data_live", "health_state_live"), wait)
            ?: screen.find("health_modem_data_live", MIN_WAIT_MS)?.let { "health_modem_data_live" }
        return if (live != null) {
            passed(SmokeCheck.FIRST_EVENT_BATCH, "Modem data is live within ${args.eventWaitSeconds} s of the app start.")
        } else {
            failed(SmokeCheck.FIRST_EVENT_BATCH, "Modem data was not live within ${args.eventWaitSeconds} s of the app start.")
        }
    }

    /**
     * The app shows the probe tier only on the research probe screen, which needs research mode.
     * The suite turns on nothing, so it cannot read the tier and says so.
     */
    private fun checkTier(args: SmokeArgs): SmokeResult {
        val expected = args.expectedTier
            ?: return failed(SmokeCheck.TIER, "No expected tier given (${SmokeArgs.ARG_EXPECTED_TIER}).")
        return SmokeResult(
            SmokeCheck.TIER,
            SmokeOutcome.NOT_JUDGED,
            "Expected $expected. The app shows the probe tier only in research mode, so the suite cannot read it.",
        )
    }

    private fun checkScreens(screen: AppScreen): SmokeResult {
        val failed = ArrayList<String>()
        for (target in SCREENS) {
            val shown = try {
                target.show(screen)
            } catch (_: RuntimeException) {
                false
            }
            if (!shown) failed += target.name
        }
        val outside = "Not reachable from a link or a row: ${UNREACHED.joinToString(", ")}."
        return if (failed.isEmpty()) {
            passed(SmokeCheck.SCREENS, "Rendered: ${SCREENS.joinToString(", ") { it.name }}. $outside")
        } else {
            failed(SmokeCheck.SCREENS, "Did not render: ${failed.joinToString(", ")}. $outside")
        }
    }

    private fun checkNoCrash(args: SmokeArgs, mark: String?, appPids: Set<Int>, bridgePids: Set<Int>): SmokeResult {
        if (mark == null) return SmokeResult(SmokeCheck.NO_CRASH, SmokeOutcome.NOT_JUDGED, "The device clock could not be read.")
        if (appPids.isEmpty() || bridgePids.isEmpty()) {
            return SmokeResult(SmokeCheck.NO_CRASH, SmokeOutcome.NOT_JUDGED, "The app or the bridge did not run at the start.")
        }
        val end = SystemClock.elapsedRealtime() + args.soakMinutes * 60_000L
        while (true) {
            val app = SmokeDevice.pidsOf(SmokeDevice.APP_PACKAGE)
            val bridge = SmokeDevice.pidsOf(SmokeDevice.BRIDGE_PROCESS)
            if (app != appPids) return failed(SmokeCheck.NO_CRASH, "The app process stopped or restarted.")
            if (bridge != bridgePids) return failed(SmokeCheck.NO_CRASH, "The bridge process stopped or restarted.")
            val crashes = SmokeDevice.crashLinesSince(mark)
            if (crashes.isNotEmpty()) {
                return failed(SmokeCheck.NO_CRASH, "${crashes.size} crash log lines name the app or the bridge.")
            }
            if (SystemClock.elapsedRealtime() >= end) break
            SystemClock.sleep(SOAK_POLL_MS)
        }
        return passed(SmokeCheck.NO_CRASH, "No crash or restart in ${args.soakMinutes} min.")
    }

    /**
     * Restore everything applies at once when its sheet opens, so the suite never opens it. The check
     * cannot judge from the restore list any more.
     */
    private fun checkNoWrite(): SmokeResult = SmokeResult(
        SmokeCheck.NO_WRITE,
        SmokeOutcome.NOT_JUDGED,
        "Restore everything applies at once, so the suite did not open it.",
    )

    /** One screen of the screens check: how to reach it and the text that proves it rendered. */
    private class ScreenTarget(val name: String, val show: (AppScreen) -> Boolean)

    private companion object {
        const val HEALTH_LINK = "nightjar-mast://health"
        const val APP_WAIT_MS = 15_000L
        const val COVER_WAIT_MS = 3_000L
        const val BRIDGE_WAIT_MS = 60_000L
        const val SCREEN_WAIT_MS = 10_000L
        const val MIN_WAIT_MS = 2_000L
        const val POLL_MS = 500L
        const val SOAK_POLL_MS = 15_000L

        val SCREENS: List<ScreenTarget> = listOf(
            ScreenTarget("Status") { linkShows(it, "nightjar-mast://status", "status_checks_title") },
            ScreenTarget("Protect") { linkShows(it, "nightjar-mast://protect", "protect_title") },
            ScreenTarget("Health") { linkShows(it, HEALTH_LINK, "health_title") },
            ScreenTarget("Lockdown sheet") { screen ->
                val shown = linkShows(screen, "nightjar-mast://lockdown", "lockdown_keeps_emergency")
                // Close the sheet without pressing its action.
                screen.back()
                shown
            },
            ScreenTarget("Settings") { screen ->
                SmokeDevice.openLink(HEALTH_LINK)
                screen.open("health_settings", SCREEN_WAIT_MS) && screen.find("settings_notifications", SCREEN_WAIT_MS) != null
            },
            ScreenTarget("Notifications") { screen ->
                SmokeDevice.openLink(HEALTH_LINK)
                screen.open("health_settings", SCREEN_WAIT_MS) &&
                    screen.open("settings_notifications", SCREEN_WAIT_MS) &&
                    screen.find("notifications_info_sub", SCREEN_WAIT_MS) != null
            },
        )

        /** Screens that need data (an incident, a tower) or a navigation entry that the app does not offer from outside. */
        val UNREACHED: List<String> = listOf(
            "Timeline", "Week", "Map", "Incident", "Evidence", "Tower", "Radio", "Rules", "Research",
            "Shield sheet", "Export sheet",
        )

        fun linkShows(screen: AppScreen, link: String, key: String): Boolean {
            SmokeDevice.openLink(link)
            return screen.find(key, SCREEN_WAIT_MS) != null
        }

        fun passed(check: SmokeCheck, detail: String) = SmokeResult(check, SmokeOutcome.PASS, detail)

        fun failed(check: SmokeCheck, detail: String) = SmokeResult(check, SmokeOutcome.FAIL, detail)
    }
}
