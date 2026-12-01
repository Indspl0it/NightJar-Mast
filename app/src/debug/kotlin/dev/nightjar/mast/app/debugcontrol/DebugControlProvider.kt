package dev.nightjar.mast.app.debugcontrol

import android.content.ContentProvider
import android.content.ContentValues
import android.database.Cursor
import android.net.Uri
import android.os.Binder
import android.os.Bundle
import android.os.Looper
import dagger.hilt.android.EntryPointAccessors
import dev.nightjar.mast.app.wiring.detection.DetectionState
import dev.nightjar.mast.core.api.action.ActualState
import dev.nightjar.mast.core.api.model.entity.JournalRecord
import dev.nightjar.mast.core.api.security.NjLog
import dev.nightjar.mast.app.wiring.research.CaptureDecodeException
import dev.nightjar.mast.replay.engine.ReplayInput
import kotlinx.coroutines.flow.count
import java.io.File
import dev.nightjar.mast.dal.api.plugin.SimSlot
import dev.nightjar.mast.quality.control.ControlCommands
import dev.nightjar.mast.quality.control.ControlJson
import dev.nightjar.mast.quality.overload.OverloadLoad
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import dev.nightjar.mast.core.api.action.Target as ActionTarget

/**
 * The debug control of the app for the overload device tests. The tests reach it
 * with `adb shell content call --uri content://dev.nightjar.mast.app.debugcontrol --method <command>`.
 *
 * Rules:
 * - It is in the debug source set only, so a release build never contains it.
 * - Every call checks the Binder caller UID. Only root (0) and shell (2000) pass.
 * - It publishes synthetic test events and switches the busy analyzer. The action reads use observe() and plan() only, which change nothing.
 * - For the modem change device tests on a lab phone it stores a user override and starts a modem
 *   backup, through the same policy engine and backup runner as the screen. It never writes to the
 *   radio itself: the enforcement runtime and the bridge guarded writer make every change, with
 *   their own checks.
 * - The query, insert, update and delete methods refuse every call.
 *
 * The result bundle holds one string, [ControlCommands.RESULT_JSON], with the key "ok". Strings in
 * the answer go through the identifier masking of [ControlJson].
 *
 * Calls arrive on a Binder thread, never on the main thread, so a call may wait for its work. Each
 * call has a time limit.
 */
public class DebugControlProvider : ContentProvider() {

    override fun onCreate(): Boolean = true

    override fun call(method: String, arg: String?, extras: Bundle?): Bundle {
        val uid = Binder.getCallingUid()
        if (!ControlCommands.isAllowedCaller(uid)) {
            NjLog.w(TAG, "Refused a call to $method from UID $uid. Only shell and root may call.")
            return result(ControlCommands.errorJson("Only shell and root may call this provider."))
        }
        if (Looper.myLooper() == Looper.getMainLooper()) {
            return result(ControlCommands.errorJson("The control does not run on the main thread."))
        }
        val json = try {
            runBlocking(Dispatchers.Default) {
                withTimeout(CALL_TIMEOUT_MS) { dispatch(method, arg, extras) }
            }
        } catch (e: Exception) {
            // The graph can be missing (for example before the application starts) or a read failed.
            NjLog.w(TAG, "The control call $method failed: ${e.javaClass.simpleName}")
            ControlCommands.errorJson("The call failed: ${e.javaClass.simpleName}")
        }
        return result(json)
    }

    private suspend fun dispatch(method: String, arg: String?, extras: Bundle?): String = when (method) {
        DebugControlCommands.EVENTS -> events(extras)
        DebugControlCommands.PROBE -> probe(extras)
        DebugControlCommands.SCHEDULER -> scheduler(arg)
        DebugControlCommands.BUSY_ON -> busyOn(extras)
        DebugControlCommands.BUSY_OFF -> busyOff()
        DebugControlCommands.MAP -> MapDebugRead.read(requireNotNull(context), System.currentTimeMillis())
        DebugControlCommands.MAP_RUN -> MapDebugRead.run(requireNotNull(context))
        DebugControlCommands.OVERRIDE -> override(extras)
        DebugControlCommands.READ -> read(extras)
        DebugControlCommands.JOURNAL -> journal(extras)
        DebugControlCommands.BACKUP_START -> backupStart()
        DebugControlCommands.BACKUP_STATE -> backupState()
        DebugControlCommands.CAPTURE_DECODE -> captureDecode(extras)
        DebugControlCommands.MAP_TOWER -> MapDebugRead.openTower(requireNotNull(context), System.currentTimeMillis())
        else -> ControlCommands.errorJson("Unknown method. Use one of ${DebugControlCommands.ALL.joinToString()}.")
    }

    private suspend fun events(extras: Bundle?): String {
        val range = DebugControlCommands.parseEventRange(
            extras?.getString(DebugControlCommands.EXTRA_FROM_MS),
            extras?.getString(DebugControlCommands.EXTRA_TO_MS),
        ).getOrElse { return ControlCommands.errorJson(it.message.orEmpty()) }
        val limit = DebugControlCommands.MAX_EVENT_ROWS
        val rows = graph().eventDao().eventsBetween(range.fromMs, range.toMs, limit = limit + 1)
        val counts = DebugControlReads.eventCounts(rows.take(limit), limitReached = rows.size > limit)
        return ControlJson.obj("ok" to true, "fromMs" to range.fromMs, "toMs" to range.toMs, "events" to counts)
    }

    private fun probe(extras: Bundle?): String {
        val request = DebugControlCommands.parseProbe(
            extras?.getString(DebugControlCommands.EXTRA_COUNT),
            extras?.getString(DebugControlCommands.EXTRA_SIM),
        ).getOrElse { return ControlCommands.errorJson(it.message.orEmpty()) }
        val before = System.currentTimeMillis()
        val report = graph().overloadLoad().burst(OverloadLoad.TYPE_PROBE, request.sim, request.count)
        return ControlJson.obj(
            "ok" to true,
            "offered" to report.offered,
            "accepted" to report.accepted,
            "refused" to report.refused,
            "fromWallMs" to before,
            "toWallMs" to System.currentTimeMillis(),
        )
    }

    private fun scheduler(analyzerId: String?): String {
        val graph = graph()
        val filter = analyzerId?.takeIf { it.isNotBlank() }?.take(MAX_ID_CHARS)
        val busStats = graph.bus().stats.value
        val detection = when (val state = graph.detection().state.value) {
            is DetectionState.Running -> mapOf(
                "state" to "running",
                "loaded" to state.loaded,
                "rejected" to state.rejected.take(MAX_LISTED),
                "activation" to state.scheduler.activation.value.analyzers
                    .filter { filter == null || it.id == filter }
                    .take(MAX_LISTED)
                    .map { a ->
                        val blockers = a.blockers.map { "${it.reason.name}:${it.subject}" }
                        mapOf("id" to a.id, "active" to a.active, "blockers" to blockers)
                    },
                "lanes" to DebugControlReads.lanesJson(state.scheduler.laneStats.value, filter),
                "laneOverflow" to state.scheduler.stats.value.laneOverflow,
                "healthNotPublished" to state.scheduler.stats.value.healthNotPublished,
            )
            is DetectionState.Failed -> mapOf("state" to "failed", "reason" to state.reason)
            else -> mapOf("state" to state.javaClass.simpleName.lowercase())
        }
        return ControlJson.obj(
            "ok" to true,
            "detection" to detection,
            "bus" to mapOf(
                "published" to busStats.published,
                "dropped" to busStats.dropped,
                "lagMs" to busStats.lagMs,
                "reorderWindowMs" to busStats.reorderWindowMs,
            ),
            "overload" to graph.overloadSession().json(),
        )
    }

    private fun busyOn(extras: Bundle?): String {
        val request = DebugControlCommands.parseBusyOn(
            extras?.getString(DebugControlCommands.EXTRA_CPU_MS),
            extras?.getString(DebugControlCommands.EXTRA_DURATION_MS),
            extras?.getString(DebugControlCommands.EXTRA_RATE),
            extras?.getString(DebugControlCommands.EXTRA_SIM),
        ).getOrElse { return ControlCommands.errorJson(it.message.orEmpty()) }
        val session = graph().overloadSession()
        session.start(request)
        NjLog.i(TAG, "Busy analyzer on: ${request.cpuMsPerEvent} ms per event, ${request.ratePerSecond} per second")
        return ControlJson.obj("ok" to true, "overload" to session.json())
    }

    private fun busyOff(): String {
        val session = graph().overloadSession()
        session.stop()
        NjLog.i(TAG, "Busy analyzer off")
        return ControlJson.obj("ok" to true, "overload" to session.json())
    }

    private suspend fun override(extras: Bundle?): String {
        val feature = DebugControlCommands.parseFeature(extras?.getString(DebugControlCommands.EXTRA_FEATURE))
            .getOrElse { return ControlCommands.errorJson(it.message.orEmpty()) }
        val value = DebugControlCommands.parseOverrideValue(extras?.getString(DebugControlCommands.EXTRA_VALUE))
            .getOrElse { return ControlCommands.errorJson(it.message.orEmpty()) }
        graph().policyEngine().setOverride(SimSlot.DEVICE, feature, value)
        NjLog.i(TAG, "Override stored: $feature=${value ?: DebugControlCommands.VALUE_CLEAR}")
        return ControlJson.obj("ok" to true, "feature" to feature, "value" to value, "wallMs" to System.currentTimeMillis())
    }

    private suspend fun read(extras: Bundle?): String {
        val feature = DebugControlCommands.parseFeature(extras?.getString(DebugControlCommands.EXTRA_FEATURE))
            .getOrElse { return ControlCommands.errorJson(it.message.orEmpty()) }
        val actions = graph().actions().filter { it.featureId == feature }
        val reads = actions.map { action ->
            val actual: ActualState? = guarded { action.observe(ActionTarget(feature, SimSlot.DEVICE)) }
            mapOf(
                "action" to action.meta.id,
                "known" to (actual?.known == true),
                "value" to actual?.value,
                "absent" to (actual?.absent == true),
            )
        }
        return ControlJson.obj("ok" to true, "feature" to feature, "reads" to reads)
    }

    private suspend fun journal(extras: Bundle?): String {
        if (extras?.containsKey(DebugControlCommands.EXTRA_FROM_MS) == true) return journalWindow(extras)
        val feature = DebugControlCommands.parseFeature(extras?.getString(DebugControlCommands.EXTRA_FEATURE))
            .getOrElse { return ControlCommands.errorJson(it.message.orEmpty()) }
        val records = guarded { graph().journalReader().recent(JOURNAL_SCAN).first() }.orEmpty()
            .filter { it.featureId == feature }
            .sortedByDescending { it.begunMs }
            .take(DebugControlCommands.MAX_JOURNAL_ROWS)
        return ControlJson.obj("ok" to true, "feature" to feature, "records" to records.map(::recordJson))
    }

    /** Every journal record of every feature that began in the window, oldest first. */
    private suspend fun journalWindow(extras: Bundle): String {
        val range = DebugControlCommands.parseEventRange(
            extras.getString(DebugControlCommands.EXTRA_FROM_MS),
            extras.getString(DebugControlCommands.EXTRA_TO_MS),
        ).getOrElse { return ControlCommands.errorJson(it.message.orEmpty()) }
        val records = guarded { graph().journalReader().recent(JOURNAL_SCAN).first() }.orEmpty()
            .filter { it.begunMs in range.fromMs..range.toMs }
            .sortedBy { it.begunMs }
            .take(DebugControlCommands.MAX_JOURNAL_WINDOW_ROWS)
        return ControlJson.obj("ok" to true, "records" to records.map(::recordJson))
    }

    private fun recordJson(record: JournalRecord): Map<String, Any?> = mapOf(
        "txn" to record.txnId.toText(),
        "action" to record.actionId,
        "mechanism" to record.mechanism,
        "target" to record.target,
        "state" to record.state.name,
        "prev" to record.prevValue,
        "prevAbsent" to record.prevAbsent,
        "new" to record.newValue,
        "readback" to record.readback,
        "reason" to record.abortReason,
        "trigger" to record.trigger,
        "revertOf" to record.revertOf?.toText(),
        "begunMs" to record.begunMs,
    )

    private suspend fun captureDecode(extras: Bundle?): String {
        val name = DebugControlCommands.parseFileName(extras?.getString(DebugControlCommands.EXTRA_FILE))
            .getOrElse { return ControlCommands.errorJson(it.message.orEmpty()) }
        val app = requireNotNull(context)
        val staged = File(File(app.noBackupFilesDir, "replay_stage"), name)
        if (!staged.isFile) return ControlCommands.errorJson("The staged file does not exist.")
        return try {
            val events = graph().captureEvents().withEvents({ staged.inputStream() }) { source ->
                source.inputs().count { it is ReplayInput.Event }
            }
            val left = File(app.noBackupFilesDir, "replay_decode").list()?.size ?: 0
            ControlJson.obj("ok" to true, "events" to events, "filesLeftInDecodeFolder" to left)
        } catch (e: CaptureDecodeException) {
            ControlJson.obj("ok" to false, "reason" to e.reason)
        }
    }

    private fun backupStart(): String {
        val runner = graph().modemBackupRunner()
        runner.start()
        return ControlJson.obj("ok" to true, "state" to runner.state.value?.toString())
    }

    private fun backupState(): String =
        ControlJson.obj("ok" to true, "state" to graph().modemBackupRunner().state.value?.toString())

    private suspend fun <T> guarded(read: suspend () -> T): T? = try {
        withTimeoutOrNull(READ_TIMEOUT_MS) { read() }
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        null
    }

    private fun graph(): DebugControlEntryPoint {
        val context = checkNotNull(context) { "The provider has no context" }
        return EntryPointAccessors.fromApplication(context.applicationContext, DebugControlEntryPoint::class.java)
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
        const val TAG = "NjDebugControl"
        const val CALL_TIMEOUT_MS = 20_000L
        const val READ_TIMEOUT_MS = 2_000L
        const val MAX_ID_CHARS = 64
        val SLOTS = listOf(SimSlot(0), SimSlot(1), SimSlot.DEVICE)
        const val MAX_LISTED = 64
        const val JOURNAL_SCAN = 500
    }
}
