package dev.nightjar.mast.quality.tests.perf

import org.json.JSONObject

/**
 * One reading of the app while it takes the replayed stream.
 *
 * @property atMs elapsed time of the reading since the start of the run.
 * @property javaHeapKb the Java heap of the app from `dumpsys meminfo`, in KB, or null when the
 *   line was not in the output.
 * @property busDropped the dropped counter of the event bus.
 * @property throttled the analyzers that run throttled at this reading.
 * @property disabled the analyzers that the scheduler disabled after failed steps.
 * @property throttleDrops the events that throttled queues dropped, summed over all analyzers.
 */
internal data class LoadSample(
    val atMs: Long,
    val javaHeapKb: Long?,
    val busDropped: Long,
    val throttled: Set<String>,
    val disabled: Set<String>,
    val throttleDrops: Long,
)

/** The analyzer modes and the throttle drops of one scheduler answer. */
internal data class SchedulerReading(val throttled: Set<String>, val disabled: Set<String>, val throttleDrops: Long)

/** The verdict of one run, with the measured values for the failure message. */
internal data class LoadVerdict(
    val heapGrowthKb: Long?,
    val busDroppedDelta: Long,
    val throttleDropDelta: Long,
    val worstThrottledShare: Double,
    val worstThrottledAnalyzer: String?,
    val problems: List<String>,
)

/**
 * The checks of the stream load run, separate from the device so that they have their own tests.
 *
 * - Heap growth: the median heap of the last window minus the median of the first window. A
 *   median ignores single readings just before a garbage collection. A run with no heap reading in
 *   either window fails: an unknown growth never passes.
 * - Bus drops: the dropped counter must not grow during the run.
 * - Throttling: the scheduler counts no throttled batches, so the share of readings in which an
 *   analyzer runs throttled stands for its share of batches. No analyzer may be throttled in more
 *   than [maxThrottledShare] of the readings, and no throttled queue may drop an event.
 */
internal object StreamLoad {
    /** The most samples a run keeps: one every 5 s for 2 h, with a margin. */
    const val MAX_SAMPLES: Int = 1_500

    fun judge(
        samples: List<LoadSample>,
        windowMs: Long,
        maxHeapGrowthKb: Long,
        maxThrottledShare: Double,
    ): LoadVerdict {
        require(windowMs > 0) { "The window must be positive." }
        require(maxThrottledShare in 0.0..1.0) { "The share must be from 0 to 1." }
        val problems = mutableListOf<String>()
        if (samples.size < 2) {
            return LoadVerdict(null, 0, 0, 0.0, null, listOf("The run has ${samples.size} readings; it needs at least 2."))
        }
        if (samples.zipWithNext().any { (a, b) -> b.atMs < a.atMs }) problems += "The readings are not in time order."

        val first = samples.first()
        val last = samples.last()
        val start = samples.filter { it.atMs <= first.atMs + windowMs }.mapNotNull { it.javaHeapKb }
        val end = samples.filter { it.atMs >= last.atMs - windowMs }.mapNotNull { it.javaHeapKb }
        val growth = if (start.isEmpty() || end.isEmpty()) null else median(end) - median(start)
        when {
            growth == null -> problems += "The heap is unknown in the first or last window."
            growth > maxHeapGrowthKb -> problems += "The Java heap grew $growth KB; the limit is $maxHeapGrowthKb KB."
        }

        // A counter that goes down means the app restarted: the run is not valid.
        val busDelta = last.busDropped - first.busDropped
        if (samples.zipWithNext().any { (a, b) -> b.busDropped < a.busDropped }) {
            problems += "The bus counters went down: the app restarted during the run."
        } else if (busDelta != 0L) {
            problems += "The bus dropped $busDelta events."
        }
        val throttleDelta = last.throttleDrops - first.throttleDrops
        if (throttleDelta != 0L) problems += "Throttled queues dropped $throttleDelta events."
        val disabled = samples.flatMapTo(sortedSetOf<String>()) { it.disabled }
        if (disabled.isNotEmpty()) problems += "Analyzers were disabled during the run: $disabled"

        val counts = HashMap<String, Int>()
        samples.forEach { sample -> sample.throttled.forEach { counts[it] = (counts[it] ?: 0) + 1 } }
        val worst = counts.maxByOrNull { it.value }
        val share = (worst?.value ?: 0).toDouble() / samples.size
        if (share > maxThrottledShare) {
            problems += "Analyzer ${worst?.key} was throttled in ${"%.2f".format(share * PERCENT)} % of the readings."
        }
        return LoadVerdict(growth, busDelta, throttleDelta, share, worst?.key, problems)
    }

    /** The Java heap in KB from the App Summary of `dumpsys meminfo`, or null when absent. */
    fun javaHeapKb(meminfo: String): Long? {
        val line = meminfo.lineSequence().firstOrNull { it.trimStart().startsWith(JAVA_HEAP) } ?: return null
        val number = line.substringAfter(JAVA_HEAP).trim().split(WHITESPACE).firstOrNull() ?: return null
        return number.toLongOrNull()?.takeIf { it >= 0 }
    }

    /**
     * The throttled analyzers and the summed throttle drops of a scheduler answer of the app debug
     * control. A detection that does not run, or an answer without lanes, fails: unknown is never
     * read as "not throttled".
     */
    fun scheduler(answer: JSONObject): SchedulerReading {
        val detection = answer.getJSONObject("detection")
        check(detection.getString("state") == "running") { "Detection does not run: ${detection.getString("state")}" }
        val lanes = detection.getJSONArray("lanes")
        val throttled = HashSet<String>()
        val disabled = HashSet<String>()
        var drops = 0L
        for (i in 0 until lanes.length()) {
            val analyzers = lanes.getJSONObject(i).getJSONArray("analyzers")
            for (j in 0 until analyzers.length()) {
                val run = analyzers.getJSONObject(j)
                when (run.getString("mode")) {
                    INLINE -> Unit
                    DISABLED -> disabled += run.getString("id")
                    // Throttled, degraded and any mode this test does not know count as throttled.
                    else -> throttled += run.getString("id")
                }
                drops = Math.addExact(drops, run.getLong("throttledDropped"))
            }
        }
        return SchedulerReading(throttled, disabled, drops)
    }

    /** The dropped counter of the bus in a scheduler answer. */
    fun busDropped(answer: JSONObject): Long = answer.getJSONObject("bus").getLong("dropped")

    private fun median(values: List<Long>): Long {
        val sorted = values.sorted()
        val mid = sorted.size / 2
        return if (sorted.size % 2 == 1) sorted[mid] else (sorted[mid - 1] + sorted[mid]) / 2
    }

    private const val JAVA_HEAP = "Java Heap:"
    private const val INLINE = "INLINE"
    private const val DISABLED = "DISABLED"
    private const val PERCENT = 100.0
    private val WHITESPACE = Regex("""\s+""")
}
