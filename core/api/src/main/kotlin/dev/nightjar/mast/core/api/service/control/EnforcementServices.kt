package dev.nightjar.mast.core.api.service.control

import dev.nightjar.mast.core.api.model.detection.IncidentId
import dev.nightjar.mast.core.api.model.detection.IncidentType
import dev.nightjar.mast.core.api.model.detection.Verdict
import dev.nightjar.mast.dal.api.plugin.ControlResult
import dev.nightjar.mast.dal.api.plugin.SimSlot
import dev.nightjar.mast.dal.api.plugin.TxnId
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow

/**
 * The progress of a restore of every change.
 *
 * @property total The number of changes to revert.
 * @property reverted The number of changes reverted so far.
 * @property failed The transactions whose revert failed or was refused. The user can retry them.
 * @property current The transaction that is being reverted now, or null between steps and at the end.
 * @property finished True for the last progress value of a restore.
 * @since apiLevel 1
 */
public data class RestoreProgress(
    public val total: Int,
    public val reverted: Int,
    public val failed: List<TxnId>,
    public val current: TxnId?,
    public val finished: Boolean,
)

/**
 * One setting that a restore of every change would put back, for the review before the restore.
 *
 * @property featureId The feature that changed the setting.
 * @property target The changed item.
 * @property simIndex The SIM slot index, or null when the setting is not for one SIM.
 * @property currentValue The value that NightJar left on the setting, as lower-case hexadecimal text, or
 *   null when the change removed the item.
 * @property stockValue The value that the restore writes back, or null when the item did not exist before.
 *   Not meaningful when [stockSaved] is false.
 * @property stockSaved False when the journal holds no stock value for the setting. The restore cannot put
 *   such a setting back.
 * @property actionId The action that changed the setting.
 * @property currentKey The feature value ("on", "off") that [currentValue] stands for, or null when the
 *   feature has no word for it.
 * @property stockKey The feature value that [stockValue] stands for, or null when the feature has no word for it.
 * @since apiLevel 1
 */
public data class RestorePreviewItem(
    public val featureId: String,
    public val target: String,
    public val simIndex: Int?,
    public val currentValue: String?,
    public val stockValue: String?,
    public val stockSaved: Boolean,
    public val actionId: String = "",
    public val currentKey: String? = null,
    public val stockKey: String? = null,
)

/**
 * The control of the enforcement module: restore and apply.
 *
 * Every change, including a revert, goes through the enforcement journal.
 *
 * @since apiLevel 1
 */
public interface EnforcementControl {
    /**
     * Reverts every change that the app made, newest first, and reports the progress. The flow
     * completes after the value with [RestoreProgress.finished] true. It serves the restore
     * everything control and the uninstall path.
     */
    public fun restoreEverything(): Flow<RestoreProgress>

    /**
     * The settings that [restoreEverything] would put back now, newest first, read from the same journal
     * grouping that the restore uses. Changes nothing. Null when the journal cannot be read or the control
     * has no preview.
     */
    public suspend fun restorePreview(): List<RestorePreviewItem>? = null

    /**
     * Applies the desired values now instead of at the next reconcile run. It serves the apply now
     * control.
     */
    public suspend fun applyNow(): ControlResult
}

/**
 * A notification to post for an incident.
 *
 * @property incidentId The incident.
 * @property type The incident type. It selects the title and the text.
 * @property verdict The verdict. It selects the channel and the priority.
 * @property sim The SIM slot of the incident.
 * @property openedMs When the incident opened, in wall-clock milliseconds.
 * @property quiet True to post without sound or vibration, for example for an update.
 * @since apiLevel 1
 */
public data class AlertRequest(
    public val incidentId: IncidentId,
    public val type: IncidentType,
    public val verdict: Verdict,
    public val sim: SimSlot,
    public val openedMs: Long,
    public val quiet: Boolean = false,
)

/**
 * Posts and removes the incident notifications.
 *
 * One incident has at most one notification: a second post for the same incident updates it.
 *
 * @since apiLevel 1
 */
public interface Notifier {
    /** Posts or updates the notification of [alert]. It serves the incident alerts. */
    public suspend fun post(alert: AlertRequest)

    /** Marks the notification of [incidentId] as resolved. Does nothing when there is none. */
    public suspend fun resolve(incidentId: IncidentId)

    /** Removes the notification of [incidentId]. Does nothing when there is none. */
    public suspend fun cancel(incidentId: IncidentId)
}

/**
 * The state of the root bridge process.
 *
 * @since apiLevel 1
 */
public enum class BridgeState {
    /** The bridge does not run. */
    STOPPED,

    /** The bridge is starting. */
    STARTING,

    /** The bridge runs and the app is connected to it. */
    RUNNING,

    /** The last start failed or the bridge died. It starts again on the next start or restart request. */
    FAILED,

    /** This device cannot run the bridge, for example without root. */
    UNAVAILABLE,
}

/**
 * The control of the root bridge process.
 *
 * A stop or a failure of the bridge leaves the radio untouched: the bridge restores the original
 * modem log mask on exit.
 *
 * @since apiLevel 1
 */
public interface BridgeControl {
    /** The state of the bridge. */
    public val state: StateFlow<BridgeState>

    /** Starts the bridge. Does nothing when it runs or is starting. */
    public suspend fun start()

    /** Stops the bridge. Does nothing when it is stopped. */
    public suspend fun stop()

    /**
     * Restarts the bridge at once. There is no wait and no retry: a failed start gives
     * [BridgeState.FAILED] and the next start or restart request is the next try.
     */
    public suspend fun restart()
}
