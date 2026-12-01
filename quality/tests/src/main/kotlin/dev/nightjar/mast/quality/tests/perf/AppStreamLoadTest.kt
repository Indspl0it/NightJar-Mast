package dev.nightjar.mast.quality.tests.perf

import android.os.SystemClock
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.nightjar.mast.quality.tests.QualityLog
import dev.nightjar.mast.quality.tests.security.DeviceShell
import org.junit.Assume.assumeTrue
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/**
 * The app takes the replayed reference stream for 10 minutes without growing its heap, dropping
 * events or throttling an analyzer.
 *
 * The host driver of the bridge throughput run starts the bridge in file-replay mode with the
 * recorded reference capture at 1,000 frames/s, then starts this test with
 * `-e nightjarPerfReplay running`. Without that argument the test is skipped, because without the
 * replay it measures nothing. `-e nightjarPerfDurationS <60..7200>` sets the run time (default 600).
 *
 * Every 5 s the test reads, as the shell UID:
 * - the Java heap of the app from `dumpsys meminfo`,
 * - the bus counters and the analyzer modes from the scheduler answer of the app debug control.
 *
 * Pass when the heap grows at most 10 MB (median of the last minute against the first minute),
 * the bus drops nothing, no throttled queue drops an event, no analyzer is disabled and no
 * analyzer is throttled in more than 1 % of the readings.
 *
 * The test only reads. It changes no setting and writes nothing to the radio, so it may run on
 * the reference phone. The replay itself reads a file and never touches the modem.
 */
@RunWith(AndroidJUnit4::class)
class AppStreamLoadTest {

    @Test
    fun theAppTakesTheReplayedStreamWithoutHeapGrowthDropsOrThrottling() {
        val args = InstrumentationRegistry.getArguments()
        assumeTrue(
            "The host driver must start the bridge replay first (-e $ARG_REPLAY running).",
            args.getString(ARG_REPLAY) == "running",
        )
        val durationMs = parseDurationS(args.getString(ARG_DURATION)) * MS_PER_S
        val samples = ArrayList<LoadSample>()
        val start = SystemClock.elapsedRealtime()
        var next = start
        while (true) {
            val now = SystemClock.elapsedRealtime()
            if (now - start > durationMs) break
            check(samples.size < StreamLoad.MAX_SAMPLES) { "Too many readings." }
            samples += read(now - start)
            next += SAMPLE_EVERY_MS
            val wait = next - SystemClock.elapsedRealtime()
            if (wait > 0) SystemClock.sleep(wait)
        }

        val verdict = StreamLoad.judge(samples, WINDOW_MS, MAX_HEAP_GROWTH_KB, MAX_THROTTLED_SHARE)
        QualityLog.i(TAG, "Stream load: ${samples.size} readings, $verdict")
        assertTrue("The app did not take the stream cleanly: ${verdict.problems}", verdict.problems.isEmpty())
    }

    private fun read(atMs: Long): LoadSample {
        val heap = StreamLoad.javaHeapKb(DeviceShell.run("dumpsys meminfo $APP_PACKAGE"))
        val answer = AppDebugControl.scheduler()
        val reading = StreamLoad.scheduler(answer)
        return LoadSample(
            atMs = atMs,
            javaHeapKb = heap,
            busDropped = StreamLoad.busDropped(answer),
            throttled = reading.throttled,
            disabled = reading.disabled,
            throttleDrops = reading.throttleDrops,
        )
    }

    internal companion object {
        const val TAG = "NjPerfStream"
        const val APP_PACKAGE = "dev.nightjar.mast"
        const val ARG_REPLAY = "nightjarPerfReplay"
        const val ARG_DURATION = "nightjarPerfDurationS"
        const val DEFAULT_DURATION_S = 600L
        const val MIN_DURATION_S = 60L
        const val MAX_DURATION_S = 7_200L
        const val MS_PER_S = 1_000L
        const val SAMPLE_EVERY_MS = 5_000L
        const val WINDOW_MS = 60_000L
        const val MAX_HEAP_GROWTH_KB = 10L * 1_024L
        const val MAX_THROTTLED_SHARE = 0.01
        private const val MAX_DURATION_CHARS = 4

        /** The run time of [text] in seconds: the default when absent, else 60 to 7200. */
        fun parseDurationS(text: String?): Long {
            if (text.isNullOrEmpty()) return DEFAULT_DURATION_S
            require(text.length <= MAX_DURATION_CHARS) { "$ARG_DURATION is too long: $text" }
            val seconds = requireNotNull(text.toLongOrNull()) { "$ARG_DURATION is not a whole number: $text" }
            require(seconds in MIN_DURATION_S..MAX_DURATION_S) {
                "$ARG_DURATION must be from $MIN_DURATION_S to $MAX_DURATION_S: $seconds"
            }
            return seconds
        }
    }
}
