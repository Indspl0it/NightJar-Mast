package dev.nightjar.mast.replay.pipeline.detection

import java.io.IOException
import java.io.InputStream

/**
 * Reads the baseline metric names from the bundled baseline config, so the guard compiler
 * accepts `baselineTail(metric, value)` and `baselineRatio(metric, value)` only for metrics that
 * have a baseline.
 *
 * The config lists each metric on one line as `- { id: <name>, ... }`. Only those lines are read,
 * and only names of lowercase letters, digits and underscores. A file that is missing, too large
 * or unreadable gives no metrics: the guards that name a metric are then rejected, and every
 * other guard still compiles.
 */
object BaselineMetricNames {
    /** The asset path of the baseline config. */
    const val ASSET_PATH: String = "analyzer-config/baselines.yaml"

    /** The largest config that is read, in bytes. */
    const val MAX_BYTES: Int = 64 * 1024

    private val METRIC_LINE = Regex("""^\s*-\s*\{\s*id:\s*([a-z0-9_]{1,64})\s*[,}]""")

    /** The metric names in [open], or none when it cannot be read. */
    fun read(open: () -> InputStream): Set<String> {
        val bytes: ByteArray? = try {
            open().use { readBounded(it) }
        } catch (_: IOException) {
            null
        } catch (_: RuntimeException) {
            null
        }
        if (bytes == null) return emptySet()
        return parse(String(bytes, Charsets.UTF_8))
    }

    /** The metric names in the config [text]. */
    fun parse(text: String): Set<String> =
        text.lineSequence().mapNotNull { METRIC_LINE.find(it)?.groupValues?.get(1) }.toCollection(LinkedHashSet())

    // Null when the stream is longer than the limit.
    private fun readBounded(input: InputStream): ByteArray? {
        val out = java.io.ByteArrayOutputStream()
        val buffer = ByteArray(8 * 1024)
        while (true) {
            val read = input.read(buffer)
            if (read < 0) break
            if (out.size() + read > MAX_BYTES) return null
            out.write(buffer, 0, read)
        }
        return out.toByteArray()
    }
}
