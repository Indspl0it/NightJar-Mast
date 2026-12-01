package dev.nightjar.mast.quality.tests.ota

import android.os.SystemClock
import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.nightjar.mast.quality.tests.failure.radio.AppControl
import dev.nightjar.mast.quality.tests.security.DeviceShell
import dev.nightjar.mast.quality.tests.tamper.APP_PACKAGE
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/**
 * A simulated system update on the phone, without a real one.
 *
 * The test stores a fake build fingerprint through the debug build override of the quality module
 * and restarts the app. The fake fingerprint keeps the real maker and model but no longer starts
 * with the profile's fingerprint prefix, like an update that the bundled profile does not know.
 * Within 60 s of the restart:
 * - the app has run the probe again and no longer uses the reference profile (no profile, the
 *   generic case), which also means no modem setting write is possible.
 * After the test the override is removed and the app restarted, also on failure, and the reference
 * profile must come back.
 *
 * The qdb mismatch cannot be simulated this way: the phone's qdb file stays the same, so the app
 * finds it again by extraction. The in-process test [OtaProbeTest] covers it.
 *
 * The test changes no phone setting and nothing on the modem. It only restarts the app, so it may
 * run on the reference phone. It needs a debug app that binds the build override where it reads
 * the fingerprint.
 */
@RunWith(AndroidJUnit4::class)
class OtaSimulationTest {

    @Test
    fun anUnknownBuildAfterAnUpdateDropsTheProfileWithinSixtySeconds() {
        call("ota_clear")
        val original = profileId(capabilities())
        assertNotNull("The phone must match a profile before the simulated update.", original)
        val fingerprint = fakeFingerprint()
        try {
            call("ota_set", mapOf("fingerprint" to fingerprint))
            restartApp()
            val elapsed = awaitTrue(REPROBE_TIMEOUT_MS) { runCatching { profileId(capabilities()) == null }.getOrDefault(false) }
            assertNotNull("The app still uses profile $original 60 s after the simulated update.", elapsed)
        } finally {
            call("ota_clear")
            restartApp()
        }
        val restored = awaitTrue(REPROBE_TIMEOUT_MS) { runCatching { profileId(capabilities()) == original }.getOrDefault(false) }
        assertNotNull("The profile did not come back after the override was removed.", restored)
    }

    @Test
    fun theFakeFingerprintKeepsTheShapeAndChangesThePrefix() {
        val real = "OnePlus/CPH2649/OP5D0DL1:16/BP2A.250605.015/1:user/release-keys"
        val fake = fakeFingerprint(real)
        assertTrue(fake.startsWith(FAKE_PREFIX))
        assertTrue("The fake must not start with the real brand.", !fake.startsWith("OnePlus/"))
        assertTrue(fake.none(Char::isWhitespace))
        assertEquals("$FAKE_PREFIX:unknown", fakeFingerprint(""))
    }

    private fun fakeFingerprint(real: String = DeviceShell.run("getprop ro.build.fingerprint").trim()): String =
        if (real.isEmpty() || real.any(Char::isWhitespace)) "$FAKE_PREFIX:unknown" else "$FAKE_PREFIX/${real.take(MAX_REAL_CHARS)}"

    private fun profileId(answer: JSONObject): String? {
        val section = answer.getJSONObject("capabilities")
        check(section.getBoolean("bound")) { "The app binds no capability registry." }
        check(!section.has("error")) { "The app could not read its capabilities: ${section.getString("error")}" }
        return if (section.isNull("profileId")) null else section.getString("profileId")
    }

    private fun capabilities(): JSONObject = call("capabilities")

    private fun restartApp() {
        DeviceShell.run("am force-stop $APP_PACKAGE")
        DeviceShell.run("monkey -p $APP_PACKAGE -c android.intent.category.LAUNCHER 1")
    }

    private fun call(method: String, extras: Map<String, String> = emptyMap()): JSONObject {
        val command = buildString {
            append("content call --uri content://").append(AppControl.AUTHORITY).append(" --method ").append(method)
            extras.forEach { (key, value) ->
                require(value.none(Char::isWhitespace)) { "No spaces allowed" }
                append(" --extra ").append(key).append(":s:").append(value)
            }
        }
        val output = DeviceShell.run(command)
        val json = AppControl.parseResult(output)
            ?: error("The app gave no control answer to $method. Is a debug app running? ${output.take(MAX_OUTPUT)}")
        check(json.optBoolean("ok", false)) { "The app refused $method: ${json.optString("error")}" }
        return json
    }

    /** Polls [condition] every second for up to [timeoutMs]. Returns the elapsed time, or null. */
    private fun awaitTrue(timeoutMs: Long, condition: () -> Boolean): Long? {
        val start = SystemClock.elapsedRealtime()
        while (SystemClock.elapsedRealtime() - start < timeoutMs) {
            if (condition()) return SystemClock.elapsedRealtime() - start
            SystemClock.sleep(POLL_MS)
        }
        return null
    }

    private companion object {
        const val REPROBE_TIMEOUT_MS = 60_000L
        const val POLL_MS = 1_000L
        const val MAX_OUTPUT = 200
        const val MAX_REAL_CHARS = 200
        const val FAKE_PREFIX = "QualityOta"
    }
}
