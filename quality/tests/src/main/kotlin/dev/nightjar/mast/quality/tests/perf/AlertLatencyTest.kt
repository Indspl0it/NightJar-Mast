package dev.nightjar.mast.quality.tests.perf

import android.os.SystemClock
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.nightjar.mast.quality.tests.QualityLog
import dev.nightjar.mast.quality.tests.failure.radio.AppControl
import dev.nightjar.mast.quality.tests.security.DeviceShell
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

/**
 * High alerts reach the notifier within 5 s of the last triggering frame.
 *
 * The host driver replays 100 trigger sequences (a redirect before security, then an unprotected
 * IMSI identity request) through the bridge file replay. It starts this test with
 * `-e nightjarPerfAlerts running`, and starts the replay when the log shows the line
 * `NjPerfAlert: ready`. Without the argument the test is skipped.
 *
 * The app measures in its debug build: the alert latency probe of the quality module keeps the
 * bridge timestamp of the last triggering frame per SIM and takes one sample at each
 * `Notifier.post`. The test clears the probe, waits for the samples and reads them through the
 * test control provider.
 *
 * Pass: at least [EXPECTED_ALERTS] samples, none dropped, every latency known and at most 5 s. A
 * sample without a trigger time is unknown and fails.
 *
 * The test only reads app state and clears the probe. It may run on the reference phone.
 */
@RunWith(AndroidJUnit4::class)
class AlertLatencyTest {

    @Test
    fun everyHighAlertIsPostedWithinFiveSecondsOfItsLastTriggeringFrame() {
        val args = InstrumentationRegistry.getArguments()
        assumeTrue(
            "The host driver must replay the trigger sequences (-e $ARG_ALERTS running).",
            args.getString(ARG_ALERTS) == "running",
        )
        val timeoutMs = AppStreamLoadTest.parseDurationS(args.getString(ARG_TIMEOUT)) * MS_PER_S
        call(RESET)
        QualityLog.i(TAG, "ready")

        val start = SystemClock.elapsedRealtime()
        var answer = call(ALERTS)
        while (samples(answer).size < EXPECTED_ALERTS && SystemClock.elapsedRealtime() - start < timeoutMs) {
            SystemClock.sleep(POLL_MS)
            answer = call(ALERTS)
        }

        val verdict = judge(answer)
        QualityLog.i(TAG, "Alert latency: $verdict")
        assertTrue("The alerts were not all fast: ${verdict.problems}", verdict.problems.isEmpty())
    }

    @Test
    fun theVerdictCountsUnknownAndSlowSamples() {
        val good = answerOf(dropped = 0, latencies = List(EXPECTED_ALERTS) { 1_200L })
        assertTrue(judge(good).problems.toString(), judge(good).problems.isEmpty())

        val few = answerOf(dropped = 0, latencies = List(EXPECTED_ALERTS - 1) { 1_200L })
        assertTrue(judge(few).problems.any { it.contains("samples") })

        val slow = answerOf(dropped = 0, latencies = List(EXPECTED_ALERTS) { if (it == 3) 5_001L else 5_000L })
        assertEquals(1, judge(slow).slow)

        val unknown = answerOf(dropped = 0, latencies = List(EXPECTED_ALERTS) { if (it == 0) null else 10L })
        assertEquals(1, judge(unknown).unknown)
        assertTrue(judge(unknown).problems.any { it.contains("no trigger time") })

        val dropped = answerOf(dropped = 2, latencies = List(EXPECTED_ALERTS) { 10L })
        assertTrue(judge(dropped).problems.any { it.contains("dropped") })
    }

    /** The result of one run. */
    internal data class AlertVerdict(val count: Int, val unknown: Int, val slow: Int, val maxMs: Long?, val problems: List<String>)

    private fun judge(answer: JSONObject): AlertVerdict {
        val latencies = samples(answer)
        val dropped = answer.getLong("dropped")
        val unknown = latencies.count { it == null }
        val known = latencies.filterNotNull()
        val slow = known.count { it > MAX_LATENCY_MS }
        val problems = buildList {
            if (latencies.size < EXPECTED_ALERTS) add("Only ${latencies.size} samples; $EXPECTED_ALERTS expected.")
            if (dropped != 0L) add("The probe dropped $dropped samples.")
            if (unknown > 0) add("$unknown samples have no trigger time.")
            if (slow > 0) add("$slow samples took more than $MAX_LATENCY_MS ms; the slowest took ${known.max()} ms.")
        }
        return AlertVerdict(latencies.size, unknown, slow, known.maxOrNull(), problems)
    }

    private fun samples(answer: JSONObject): List<Long?> {
        val array = answer.getJSONArray("samples")
        return (0 until array.length()).map { i ->
            val sample = array.getJSONObject(i)
            if (sample.isNull("latencyMs")) null else sample.getLong("latencyMs")
        }
    }

    private fun answerOf(dropped: Long, latencies: List<Long?>): JSONObject = JSONObject()
        .put("ok", true)
        .put("dropped", dropped)
        .put(
            "samples",
            org.json.JSONArray().apply {
                latencies.forEach { put(JSONObject().put("sim", 0).put("latencyMs", it ?: JSONObject.NULL)) }
            },
        )

    private fun call(method: String): JSONObject {
        val output = DeviceShell.run("content call --uri content://${AppControl.AUTHORITY} --method $method")
        val json = AppControl.parseResult(output)
            ?: error("The app gave no control answer to $method. Is a debug app installed? ${output.take(MAX_OUTPUT)}")
        check(json.optBoolean("ok", false)) { "The app refused $method: ${json.optString("error")}" }
        return json
    }

    private companion object {
        const val TAG = "NjPerfAlert"
        const val ARG_ALERTS = "nightjarPerfAlerts"
        const val ARG_TIMEOUT = "nightjarPerfAlertTimeoutS"
        const val ALERTS = "alerts"
        const val RESET = "alerts_reset"
        const val EXPECTED_ALERTS = 100
        const val MAX_LATENCY_MS = 5_000L
        const val MS_PER_S = 1_000L
        const val POLL_MS = 2_000L
        const val MAX_OUTPUT = 200
    }
}
