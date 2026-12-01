package dev.nightjar.mast.perf

import dev.nightjar.mast.dal.registry.lint.JsonLimits
import dev.nightjar.mast.dal.registry.lint.JsonNull
import dev.nightjar.mast.dal.registry.lint.JsonNumber
import dev.nightjar.mast.dal.registry.lint.JsonObject
import dev.nightjar.mast.dal.registry.lint.JsonParser
import dev.nightjar.mast.dal.registry.lint.JsonValue
import dev.nightjar.mast.portability.RepoFiles
import java.io.File
import java.util.Locale

/**
 * The result of one benchmark: the duration of each measured run over [events] events.
 *
 * @property name The benchmark name, the key in the baseline file.
 * @property events The events that one run processes.
 * @property runsNs The duration of each measured run, in nanoseconds, in run order.
 */
internal data class BenchResult(val name: String, val events: Long, val runsNs: List<Long>) {
    init {
        require(events > 0) { "A benchmark must process events." }
        require(runsNs.isNotEmpty()) { "A benchmark needs one measured run or more." }
    }

    /** The throughput of each run, in events per second. A run of 0 ns counts as 1 ns. */
    val eventsPerSecond: List<Double>
        get() = runsNs.map { events * NANOS_PER_SECOND / it.coerceAtLeast(1L).toDouble() }

    /** The median throughput, in events per second. It is the value that the checks compare. */
    val medianEventsPerSecond: Double
        get() {
            val sorted = eventsPerSecond.sorted()
            val middle = sorted.size / 2
            return if (sorted.size % 2 == 1) sorted[middle] else (sorted[middle - 1] + sorted[middle]) / 2.0
        }

    private companion object {
        const val NANOS_PER_SECOND = 1_000_000_000.0
    }
}

/**
 * Runs a benchmark in the JMH style: warm-up runs that are not measured, then measured runs. Each
 * run gives its own duration, so a run can leave its setup and its checks out of the time.
 *
 * The counts come from the system properties `nightjar.perf.warmups` and
 * `nightjar.perf.iterations`, held in a range, so a bad value never makes the run endless.
 */
internal object PerfRunner {
    const val DEFAULT_WARMUPS: Int = 2
    const val DEFAULT_ITERATIONS: Int = 5
    private const val MAX_WARMUPS = 20
    private const val MAX_ITERATIONS = 50

    val warmups: Int
        get() = intProperty("nightjar.perf.warmups", DEFAULT_WARMUPS, 0..MAX_WARMUPS)

    val iterations: Int
        get() = intProperty("nightjar.perf.iterations", DEFAULT_ITERATIONS, 1..MAX_ITERATIONS)

    /** Runs [run] [warmups] plus [iterations] times. [run] returns the measured nanoseconds. */
    fun measure(name: String, events: Long, run: () -> Long): BenchResult {
        repeat(warmups) { run() }
        val runs = List(iterations) { run() }
        return BenchResult(name, events, runs)
    }

    private fun intProperty(key: String, default: Int, range: IntRange): Int =
        System.getProperty(key)?.trim()?.toIntOrNull()?.coerceIn(range) ?: default
}

/**
 * The stored baseline: the floor that every benchmark must reach, the allowed regression, and the
 * median of each benchmark on the CI runner. A benchmark with no stored median (null) is checked
 * against the floor only, until a run on the CI runner records it.
 */
internal data class PerfBaseline(
    val minEventsPerSecond: Double,
    val maxRegression: Double,
    val medians: Map<String, Double?>,
) {
    init {
        require(minEventsPerSecond > 0.0) { "The floor must be above 0 events per second." }
        require(maxRegression in 0.0..1.0) { "The allowed regression must be from 0 to 1." }
    }

    /** The lowest median that passes for [name]: the floor, or the baseline less the regression. */
    fun requiredFor(name: String): Double {
        val stored = medians[name] ?: return minEventsPerSecond
        return maxOf(minEventsPerSecond, stored * (1.0 - maxRegression))
    }

    /** The problem with [result], or null when it passes. */
    fun problemOf(result: BenchResult): String? {
        if (result.name !in medians) return "${result.name} has no entry in the baseline file."
        val median = result.medianEventsPerSecond
        val required = requiredFor(result.name)
        if (median >= required) return null
        return String.format(
            Locale.ROOT,
            "%s: median %.0f events/s is below the required %.0f events/s (floor %.0f, baseline %s, regression %.0f %%).",
            result.name,
            median,
            required,
            minEventsPerSecond,
            medians[result.name]?.let { String.format(Locale.ROOT, "%.0f", it) } ?: "not recorded",
            maxRegression * PERCENT,
        )
    }

    companion object {
        /** The baseline file, below the repository root. */
        const val PATH: String = "quality/static/src/test/resources/perf-baseline.json"

        private const val MAX_BYTES = 64 * 1024
        private const val PERCENT = 100.0

        /** Reads and checks the baseline file. A missing or malformed value fails the run. */
        fun load(): PerfBaseline {
            val file = RepoFiles.find(PATH)
            check(file.isFile && file.length() <= MAX_BYTES) { "$PATH is missing or larger than $MAX_BYTES bytes." }
            return parse(file.readBytes())
        }

        /** Parses the baseline JSON. Throws [IllegalStateException] for a value that does not fit. */
        fun parse(bytes: ByteArray): PerfBaseline {
            val root = JsonParser(JsonLimits(maxBytes = MAX_BYTES)).parse(bytes) as? JsonObject
                ?: error("The baseline must be a JSON object.")
            val floor = number(root.members["min_events_per_second"], "min_events_per_second")
                ?: error("min_events_per_second is required.")
            val regression = number(root.members["max_regression"], "max_regression")
                ?: error("max_regression is required.")
            val benchmarks = root.members["benchmarks"] as? JsonObject ?: error("benchmarks must be an object.")
            val medians = benchmarks.members.mapValues { (key, value) -> number(value, "benchmarks.$key") }
            medians.forEach { (key, value) -> check(value == null || value > 0.0) { "benchmarks.$key must be above 0." } }
            return PerfBaseline(floor, regression, medians)
        }

        private fun number(value: JsonValue?, name: String): Double? = when (value) {
            null, JsonNull -> null
            is JsonNumber -> value.text.toDoubleOrNull()?.takeIf { it.isFinite() } ?: error("$name is not a finite number.")
            else -> error("$name must be a number or null.")
        }
    }
}

/**
 * Writes the results to the report folder: one line per benchmark in `summary.txt`, and
 * `perf-baseline.candidate.json` with the measured medians, which a maintainer copies over the
 * baseline file after a run on the CI runner.
 */
internal object PerfReport {
    private const val DIR_PROPERTY = "nightjar.perf.reportDir"
    private const val DEFAULT_DIR = "build/reports/perf"

    fun directory(): File = File(System.getProperty(DIR_PROPERTY)?.takeIf { it.isNotBlank() } ?: DEFAULT_DIR)

    @Synchronized
    fun write(baseline: PerfBaseline, result: BenchResult) {
        val dir = directory()
        if (!dir.isDirectory && !dir.mkdirs()) return
        val perRun = result.eventsPerSecond.joinToString(", ") { String.format(Locale.ROOT, "%.0f", it) }
        val line = String.format(
            Locale.ROOT,
            "%s: %d events, median %.0f events/s, required %.0f events/s, runs [%s]%n",
            result.name,
            result.events,
            result.medianEventsPerSecond,
            baseline.requiredFor(result.name),
            perRun,
        )
        val summary = File(dir, "summary.txt")
        // The first result of this run replaces the summary of an earlier run.
        if (measured.isEmpty()) summary.writeText(line) else summary.appendText(line)
        measured[result.name] = result.medianEventsPerSecond
        writeCandidate(dir, baseline)
    }

    private val measured = LinkedHashMap<String, Double>()

    private fun writeCandidate(dir: File, baseline: PerfBaseline) {
        val names = (baseline.medians.keys + measured.keys).distinct()
        val entries = names.joinToString(",\n") { name ->
            val value = measured[name] ?: baseline.medians[name]
            "    \"$name\": " + (value?.let { String.format(Locale.ROOT, "%.0f", it) } ?: "null")
        }
        val text = buildString {
            append("{\n")
            append("  \"schema\": 1,\n")
            append("  \"unit\": \"events_per_second\",\n")
            append(String.format(Locale.ROOT, "  \"min_events_per_second\": %.0f,\n", baseline.minEventsPerSecond))
            append(String.format(Locale.ROOT, "  \"max_regression\": %.2f,\n", baseline.maxRegression))
            append("  \"benchmarks\": {\n")
            append(entries)
            append("\n  }\n}\n")
        }
        File(dir, "perf-baseline.candidate.json").writeText(text)
    }
}
