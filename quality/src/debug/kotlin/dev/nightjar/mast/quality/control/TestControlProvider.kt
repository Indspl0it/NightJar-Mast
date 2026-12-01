package dev.nightjar.mast.quality.control

import android.content.ContentProvider
import android.content.ContentValues
import android.database.Cursor
import android.net.Uri
import android.os.Binder
import android.os.Bundle
import android.os.SystemClock
import dagger.hilt.android.EntryPointAccessors
import dev.nightjar.mast.core.api.security.NjLog

/**
 * The test control surface of debug builds. The device tests reach it with
 * `adb shell content call --uri content://<app id>.quality.control --method <command> ...`.
 *
 * Rules:
 * - It is in the debug source set only, so a release build never contains it.
 * - It is exported, but every call checks the Binder caller UID. Only root (0) and shell (2000)
 *   pass. Any other caller gets an error and a warning in the log.
 * - It dumps state as JSON with identifiers masked (see [ControlCommands] and [ControlDump]).
 * - It runs no command and writes nothing to the radio or to the settings. The query, insert,
 *   update and delete methods refuse every call.
 *
 * The result bundle holds one string, [ControlCommands.RESULT_JSON]. It always has the key "ok".
 */
public class TestControlProvider : ContentProvider() {

    override fun onCreate(): Boolean = true

    override fun call(method: String, arg: String?, extras: Bundle?): Bundle {
        val uid = Binder.getCallingUid()
        if (!ControlCommands.isAllowedCaller(uid)) {
            NjLog.w(TAG, "Refused a call to $method from UID $uid. Only shell and root may call.")
            return result(ControlCommands.errorJson("Only shell and root may call this provider."))
        }
        val json = try {
            when (method) {
                ControlCommands.DUMP -> dump()
                ControlCommands.ALERTS -> ControlDump.alerts(entryPoint().alertProbe())
                ControlCommands.ALERTS_RESET -> {
                    entryPoint().alertProbe().reset()
                    ControlJson.obj("ok" to true)
                }
                ControlCommands.OTA_SET -> otaSet(extras)
                ControlCommands.OTA_CLEAR -> ControlJson.obj("ok" to entryPoint().buildOverride().clear())
                ControlCommands.CAPABILITIES -> ControlDump.capabilities(entryPoint().capabilities().orElse(null))
                else -> ControlCommands.errorJson(
                    "Unknown method. Use dump, alerts, alerts_reset, ota_set, ota_clear or capabilities.",
                )
            }
        } catch (e: Exception) {
            // The graph can be missing, for example before the application starts.
            NjLog.w(TAG, "The control call $method failed: ${e.javaClass.simpleName}")
            ControlCommands.errorJson("The call failed: ${e.javaClass.simpleName}")
        }
        return result(json)
    }

    private fun otaSet(extras: Bundle?): String {
        val fingerprint = extras?.getString(ControlCommands.EXTRA_FINGERPRINT)
        val extBuildId = extras?.getString(ControlCommands.EXTRA_EXT_BUILD_ID)
        val error = entryPoint().buildOverride().set(fingerprint, extBuildId)
        if (error != null) return ControlCommands.errorJson(error)
        NjLog.i(TAG, "Stored a fake build. It applies at the next app start.")
        return ControlJson.obj("ok" to true)
    }

    private fun dump(): String {
        val graph = entryPoint()
        return ControlDump.build(
            notifierBound = graph.notifier().isPresent,
            bus = graph.eventBus().orElse(null),
            bridge = graph.bridgeControl().orElse(null),
            elapsedRealtimeMs = SystemClock.elapsedRealtime(),
        )
    }

    private fun entryPoint(): ControlEntryPoint {
        val context = checkNotNull(context) { "The provider has no context" }
        return EntryPointAccessors.fromApplication(context.applicationContext, ControlEntryPoint::class.java)
    }

    private fun result(json: String): Bundle = Bundle().apply { putString(ControlCommands.RESULT_JSON, json) }

    // The provider holds no table. Every data method refuses.

    override fun query(
        uri: Uri,
        projection: Array<out String>?,
        selection: String?,
        selectionArgs: Array<out String>?,
        sortOrder: String?,
    ): Cursor? = null

    override fun getType(uri: Uri): String? = null

    override fun insert(uri: Uri, values: ContentValues?): Uri? = null

    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int = 0

    override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?): Int =
        0

    private companion object {
        const val TAG = "NjControl"
    }
}
