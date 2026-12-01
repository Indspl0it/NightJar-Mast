package dev.nightjar.mast.recorder.budget

import android.content.Context
import android.util.Log
import org.json.JSONObject
import java.io.File

/**
 * The committed storage budget (`budget-baseline.json` in the androidTest resources) and the
 * report file that a device run writes.
 *
 * A device run cannot change the source tree. It writes its measured values to
 * `<external files>/budget/<name>.json` on the device and logs the path with the tag
 * [LOG_TAG]. Copy the values into `budget-baseline.json` after the run.
 */
internal object BudgetBaseline {
    const val LOG_TAG: String = "NightJarBudget"
    private const val RESOURCE = "budget-baseline.json"

    /** One category line of the baseline. A null value is not set or not measured. */
    data class CategoryLine(val capBytes: Long, val estimateBytesPerDay: Long?)

    /** The category lines by category key. A missing or unreadable file gives an empty map. */
    fun categories(): Map<String, CategoryLine> {
        val text = javaClass.classLoader?.getResourceAsStream(RESOURCE)?.use { it.readBytes().decodeToString() }
            ?: return emptyMap()
        val root = runCatching { JSONObject(text) }.getOrNull() ?: return emptyMap()
        val categories = root.optJSONObject("categories") ?: return emptyMap()
        val out = LinkedHashMap<String, CategoryLine>()
        for (key in categories.keys()) {
            val line = categories.optJSONObject(key) ?: continue
            val cap = line.optLong("cap_bytes", -1L)
            if (cap <= 0L) continue
            out[key] = CategoryLine(cap, line.positiveLongOrNull("estimate_bytes_per_day"))
        }
        return out
    }

    /** Writes [report] as `<external files>/budget/<name>.json`, logs its path and returns it. */
    fun writeReport(context: Context, name: String, report: JSONObject): File? {
        val dir = context.getExternalFilesDir("budget") ?: return null
        if (!dir.isDirectory && !dir.mkdirs()) return null
        val file = File(dir, "$name.json")
        return runCatching {
            file.writeText(report.toString(2))
            Log.i(LOG_TAG, "Budget report written to ${file.absolutePath}")
            file
        }.getOrNull()
    }

    private fun JSONObject.positiveLongOrNull(name: String): Long? =
        if (isNull(name) || !has(name)) null else optLong(name, -1L).takeIf { it > 0L }
}
