package dev.nightjar.mast.recorder.budget

import android.os.SystemClock
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.util.concurrent.TimeUnit

/**
 * Measures how fast the app database grows while the recorder runs in the installed app.
 *
 * The test reads the size of the app database and its write-ahead log every hour for
 * `soakHours` hours (default 24), then writes the growth in bytes per day to
 * `<external files>/budget/soak.json` and logs the path with the tag `NightJarBudget`.
 *
 * Procedure (reference device, two SIMs, standard mask, recorder on):
 * 1. Install the app and start the recorder. Keep the phone in normal use.
 * 2. Grant root to the test package once (the app database is readable only by root).
 * 3. Run `./gradlew :core:recorder:connectedDebugAndroidTest
 *    -Pandroid.testInstrumentationRunnerArguments.class=dev.nightjar.mast.recorder.budget.StorageGrowthSoakTest
 *    -Pandroid.testInstrumentationRunnerArguments.budgetSoak=true`.
 *    Optional arguments: `soakHours` (1 to 72), `appPackage` (default `dev.nightjar.mast`).
 * 4. Copy `total_db_bytes_per_day` and the per-category values into `budget-baseline.json`.
 *
 * The run compares each measured category with `estimate_bytes_per_day` of the baseline (the
 * estimate column of the budget table) and writes the verdicts as `estimate_check`. It fails when
 * a category grows faster than its estimate; then the budget table needs the measured value.
 *
 * The test runs only when `budgetSoak=true` is given, because it takes a day. It only reads file
 * sizes: it changes no setting, no app data and no radio state.
 *
 * The app database is encrypted, so the test cannot split the growth into categories. The
 * per-category values come from the Keep history screen of the app at the start and the end of
 * the run, entered with the arguments `startCategories` and `endCategories`
 * (`events=123,signal=456,...` in bytes). Without them the per-category values stay null.
 */
@RunWith(AndroidJUnit4::class)
class StorageGrowthSoakTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val arguments = InstrumentationRegistry.getArguments()

    @Test
    fun databaseGrowthPerDay() {
        assumeTrue("Soak runs only with budgetSoak=true", arguments.getString("budgetSoak") == "true")
        val hours = arguments.getString("soakHours")?.toLongOrNull()?.coerceIn(1L, MAX_HOURS) ?: DEFAULT_HOURS
        val appPackage = arguments.getString("appPackage")?.takeIf { PACKAGE.matches(it) } ?: DEFAULT_PACKAGE
        val files = DB_FILES.map { "/data/data/$appPackage/databases/$it" }

        val startBytes = databaseBytes(files)
        assertTrue("Cannot read the app database size as root. Grant root to the test package.", startBytes != null)
        val startNs = SystemClock.elapsedRealtimeNanos()
        val samples = JSONArray().put(sample(0L, startBytes))

        for (hour in 1..hours) {
            SystemClock.sleep(TimeUnit.HOURS.toMillis(1))
            samples.put(sample(hour, databaseBytes(files)))
        }

        val endBytes = databaseBytes(files)
        assertTrue("Cannot read the app database size at the end of the run.", endBytes != null)
        val elapsedNs = SystemClock.elapsedRealtimeNanos() - startNs
        val perDay = perDay((endBytes ?: 0L) - (startBytes ?: 0L), elapsedNs)

        val start = parseCategories(arguments.getString("startCategories"))
        val end = parseCategories(arguments.getString("endCategories"))
        val measured = RecorderCategory.entries.associate { category ->
            val from = start[category.key]
            val to = end[category.key]
            category.key to if (from != null && to != null) perDay(to - from, elapsedNs) else null
        }
        val check = estimateCheck(measured, BudgetBaseline.categories())

        val categories = JSONObject()
        for ((key, value) in measured) categories.put(key, value ?: JSONObject.NULL)
        val verdicts = JSONObject()
        for ((key, verdict) in check) verdicts.put(key, verdict.key)
        BudgetBaseline.writeReport(
            instrumentation.context,
            "soak",
            JSONObject()
                .put("hours", hours)
                .put("measured_on", System.currentTimeMillis())
                .put("total_db_bytes_per_day", perDay)
                .put("measured_bytes_per_day", categories)
                .put("estimate_check", verdicts)
                .put("samples", samples),
        )

        // The report is written first, so a run over an estimate still leaves its values.
        val over = check.filterValues { it == EstimateVerdict.OVER }.keys
        assertTrue(
            "Growth over the estimate column for: ${over.joinToString()}. " +
                "See soak.json and update the budget table with the measured values.",
            over.isEmpty(),
        )
    }

    /** The estimate check of the soak. It runs on every device run, without the soak argument. */
    @Test
    fun estimateCheckDecidesEachCategory() {
        val baseline = mapOf(
            "events" to BudgetBaseline.CategoryLine(capBytes = 300L, estimateBytesPerDay = 30L),
            "signal" to BudgetBaseline.CategoryLine(capBytes = 120L, estimateBytesPerDay = 10L),
            "activity" to BudgetBaseline.CategoryLine(capBytes = 50L, estimateBytesPerDay = null),
        )
        val check = estimateCheck(
            mapOf("events" to 30L, "signal" to 11L, "activity" to 1L, "rollups" to 1L, "other" to null),
            baseline,
        )
        assertEquals(EstimateVerdict.WITHIN, check["events"])
        assertEquals(EstimateVerdict.OVER, check["signal"])
        assertEquals(EstimateVerdict.NOT_MEASURED, check["activity"])
        assertEquals(EstimateVerdict.NOT_MEASURED, check["rollups"])
        assertEquals(EstimateVerdict.NOT_MEASURED, check["other"])
        assertEquals(EstimateVerdict.WITHIN, estimateCheck(mapOf("events" to -5L), baseline)["events"])

        // The committed baseline has an estimate for every category.
        val committed = BudgetBaseline.categories()
        for (category in RecorderCategory.entries) {
            assertTrue(
                "${category.key}: no estimate in budget-baseline.json",
                committed[category.key]?.estimateBytesPerDay != null,
            )
        }
    }

    /** The result of one category against the estimate column of the budget table. */
    internal enum class EstimateVerdict(val key: String) {
        /** The measured growth is at or below the estimate. */
        WITHIN("within"),

        /** The measured growth is above the estimate. */
        OVER("over"),

        /** The growth or the estimate is not known, so nothing is decided. It never counts as a pass. */
        NOT_MEASURED("not_measured"),
    }

    /** The bytes of [files] together, read as root. A missing file counts as 0; no root gives null. */
    private fun databaseBytes(files: List<String>): Long? {
        var total = 0L
        var anyRead = false
        for (path in files) {
            val out = rootStat(path)
            when {
                out == null -> return null
                out.isEmpty() -> Unit
                else -> {
                    total += out.toLongOrNull() ?: continue
                    anyRead = true
                }
            }
        }
        return total.takeIf { anyRead }
    }

    /**
     * Runs `stat -c %s <path>` as root. Returns the output, an empty string when the file does not
     * exist, or null when root is not available.
     */
    private fun rootStat(path: String): String? = try {
        val process = ProcessBuilder("su", "-c", "stat -c %s '$path' 2>/dev/null || true")
            .redirectErrorStream(true)
            .start()
        val finished = process.waitFor(ROOT_TIMEOUT_S, TimeUnit.SECONDS)
        if (!finished) {
            process.destroy()
            null
        } else if (process.exitValue() != 0) {
            null
        } else {
            process.inputStream.bufferedReader().use { it.readText() }.trim()
        }
    } catch (@Suppress("TooGenericExceptionCaught", "SwallowedException") e: Exception) {
        null
    }

    private fun sample(hour: Long, bytes: Long?): JSONObject =
        JSONObject().put("hour", hour).put("db_bytes", bytes ?: JSONObject.NULL)

    private fun perDay(bytes: Long, elapsedNs: Long): Long =
        if (elapsedNs <= 0L) 0L else (bytes.toDouble() * TimeUnit.DAYS.toNanos(1) / elapsedNs).toLong()

    /** Parses `events=123,signal=456`. Bad entries are left out. */
    private fun parseCategories(text: String?): Map<String, Long> {
        if (text.isNullOrBlank()) return emptyMap()
        val keys = RecorderCategory.entries.map { it.key }.toSet()
        return text.split(',').mapNotNull { entry ->
            val parts = entry.split('=')
            val key = parts.getOrNull(0)?.trim()
            val value = parts.getOrNull(1)?.trim()?.toLongOrNull()
            if (parts.size == 2 && key != null && key in keys && value != null && value >= 0L) key to value else null
        }.toMap()
    }

    internal companion object {
        /**
         * The verdict of each category: the measured bytes per day ([measured], null when not
         * known) against the estimate of [baseline]. A category without a baseline line or an
         * estimate is not measured. Shrinking during the run (a trim) is within the estimate.
         */
        fun estimateCheck(
            measured: Map<String, Long?>,
            baseline: Map<String, BudgetBaseline.CategoryLine>,
        ): Map<String, EstimateVerdict> = measured.mapValues { (key, bytes) ->
            val estimate = baseline[key]?.estimateBytesPerDay
            when {
                bytes == null || estimate == null -> EstimateVerdict.NOT_MEASURED
                bytes <= estimate -> EstimateVerdict.WITHIN
                else -> EstimateVerdict.OVER
            }
        }

        const val DEFAULT_HOURS: Long = 24L
        const val MAX_HOURS: Long = 72L
        const val ROOT_TIMEOUT_S: Long = 30L
        const val DEFAULT_PACKAGE: String = "dev.nightjar.mast"
        val PACKAGE = Regex("[a-zA-Z][a-zA-Z0-9_]*(\\.[a-zA-Z][a-zA-Z0-9_]*)+")
        val DB_FILES = listOf("nightjar.db", "nightjar.db-wal")
    }
}
