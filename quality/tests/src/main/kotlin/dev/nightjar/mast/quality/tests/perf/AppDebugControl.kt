package dev.nightjar.mast.quality.tests.perf

import dev.nightjar.mast.quality.tests.failure.radio.AppControl
import dev.nightjar.mast.quality.tests.security.DeviceShell
import org.json.JSONObject

/**
 * Client of the app debug control of the debug app, through `content call` in the shell. The
 * control accepts only the shell UID and root.
 *
 * Every answer is JSON with the key "ok". A missing control (a release app) gives no JSON, and the
 * call fails with that reason. A missing key is an error, never a default.
 */
internal object AppDebugControl {
    const val AUTHORITY: String = "dev.nightjar.mast.app.debugcontrol"

    /** The detection scheduler state, or the state of the one analyzer [analyzerId]. */
    fun scheduler(analyzerId: String? = null): JSONObject = call("scheduler", arg = analyzerId)

    private fun call(method: String, arg: String? = null): JSONObject {
        require(arg == null || arg.none(Char::isWhitespace)) { "No spaces allowed" }
        val command = buildString {
            append("content call --uri content://").append(AUTHORITY).append(" --method ").append(method)
            if (arg != null) append(" --arg ").append(arg)
        }
        val output = DeviceShell.run(command)
        val json = AppControl.parseResult(output)
            ?: error(
                "The app gave no debug control answer to $method. Is the debug app installed? " +
                    "Output: ${output.take(200)}",
            )
        check(json.optBoolean("ok", false)) { "The app refused $method: ${json.optString("error")}" }
        return json
    }
}
