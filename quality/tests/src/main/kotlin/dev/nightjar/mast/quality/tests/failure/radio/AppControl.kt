package dev.nightjar.mast.quality.tests.failure.radio

import dev.nightjar.mast.quality.tests.security.DeviceShell
import org.json.JSONObject

/**
 * Client of the test control provider of the debug app, through `content call` in the shell.
 * The provider accepts only the shell UID and root, so the call runs through UiAutomation.
 *
 * Every answer is JSON with the key "ok". A missing provider (a release app, or an app without
 * the quality module) gives no JSON, and the call fails with that reason. Unknown never reads
 * as a value: a missing key is an error, not a default.
 */
internal object AppControl {
    const val AUTHORITY: String = "dev.nightjar.mast.quality.control"

    /** The state dump of the app. */
    fun dump(): JSONObject = call("dump")

    /**
     * The state of the bridge as the app sees it, for example `RUNNING`, or null when the app
     * binds no bridge control yet.
     */
    fun bridgeState(): String? {
        val bridge = dump().getJSONObject("bridge")
        if (!bridge.getBoolean("bound")) return null
        check(!bridge.has("error")) { "The app could not read the bridge state: ${bridge.getString("error")}" }
        return bridge.getString("state")
    }

    private fun call(method: String, arg: String? = null, extras: String = ""): JSONObject {
        val command = buildString {
            append("content call --uri content://").append(AUTHORITY).append(" --method ").append(method)
            if (arg != null) append(" --arg ").append(arg)
            append(extras)
        }
        val output = DeviceShell.run(command)
        val json = parseResult(output)
            ?: error("The app gave no control answer to $method. Is a debug app installed? Output: ${output.take(200)}")
        check(json.optBoolean("ok", false)) { "The app refused $method: ${json.optString("error")}" }
        return json
    }

    /**
     * The JSON in `content call` output, which looks like `Result: Bundle[{json={...}}]`, or null.
     * The JSON object is the text from the first `{` after `json=` to its matching `}`.
     */
    fun parseResult(output: String): JSONObject? {
        val start = output.indexOf("json={").takeIf { it >= 0 }?.plus("json=".length) ?: return null
        var depth = 0
        var inString = false
        var escaped = false
        for (i in start until output.length) {
            val c = output[i]
            when {
                escaped -> escaped = false
                inString && c == '\\' -> escaped = true
                c == '"' -> inString = !inString
                inString -> Unit
                c == '{' -> depth++
                c == '}' -> {
                    depth--
                    if (depth == 0) return runCatching { JSONObject(output.substring(start, i + 1)) }.getOrNull()
                }
            }
        }
        return null
    }
}
