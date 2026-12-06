package dev.nightjar.mast.ui.incident.detail.vm

import androidx.compose.runtime.Immutable
import dev.nightjar.mast.core.api.model.detection.IncidentType
import dev.nightjar.mast.core.api.model.detection.UserVerdict
import dev.nightjar.mast.core.api.model.detection.Verdict
import dev.nightjar.mast.core.api.model.tower.TowerState
import nightjar.contract.v1.NetType
import java.time.ZoneId

/** How strong one signal is. Never a percentage. */
enum class ReasonStrength { STRONG, MEDIUM, WEAK }

/** One signal of the incident: a finding reason as one terse line. */
@Immutable
data class ReasonItem(
    val text: String,
    val strength: ReasonStrength,
    val atMs: Long? = null,
    /** The finding reason id, for the lines that add a technical sub line. */
    val reason: String? = null,
    val cellId: Long? = null,
    val net: NetType? = null,
)

/** What a step of "What happened" is. */
enum class StepKind {
    /** Something the modem or the network did. [StepItem.text] says what. */
    EVENT,

    /** A step that is part of the incident: a strong signal. [StepItem.text] says what. */
    FLAGGED,

    /** A change NightJar made. [StepItem.featureName] names it, [StepItem.revertedMs] says when it ended. */
    CHANGE,

    /** The SIM is back on another network type after the incident. [StepItem.net] says which. */
    RETURN,
}

/**
 * One numbered step of "What happened".
 *
 * @property cellId the cell of the step, or null.
 * @property featureName the plain name of the change of a [StepKind.CHANGE] step, or null when unknown.
 * @property revertedMs when the change was put back, or null while it holds.
 */
@Immutable
data class StepItem(
    val atMs: Long,
    val kind: StepKind,
    val text: String? = null,
    val cellId: Long? = null,
    val net: NetType? = null,
    val reason: String? = null,
    val featureName: String? = null,
    val revertedMs: Long? = null,
)

/**
 * The cell of the incident, from this phone's own history.
 *
 * @property cellKey the canonical cell key.
 * @property cellId the cell ID of the serving cell. The screen has a cell section only with one.
 * @property state the state of the cell in the list of known towers, or null when the phone has no state
 *   for it. [TowerState.UNTRUSTED] means the user or the app marked it.
 * @property uncertaintyM the radius of the position estimate in metres, or null.
 */
@Immutable
data class IncidentCell(
    val cellKey: String,
    val cellId: Long,
    val netType: NetType?,
    val placeName: String?,
    val state: TowerState?,
    val latitude: Double?,
    val longitude: Double?,
    val firstSeenMs: Long?,
    val uncertaintyM: Int?,
    val mcc: String?,
    val mnc: String?,
    val area: Long?,
    val arfcn: Int?,
    val band: String?,
)

/** One network span of the SIM around the incident, for the ladder. */
@Immutable
data class NetSpan(val startMs: Long, val endMs: Long, val netType: NetType)

/**
 * The identity request rate: events per 3 hour bin over 7 days, and the usual range of one bin.
 *
 * @property counts one count per bin, [BINS_PER_DAY] bins per day, oldest first. Null: no data.
 * @property dayStartsMs the start of each day, oldest first, in the zone of the screen.
 * @property incidentBin the bin of the incident, or -1 when the incident is outside the 7 days.
 */
@Immutable
data class RateHistory(
    val dayStartsMs: List<Long>,
    val counts: List<Int?>,
    val usualLow: Int,
    val usualHigh: Int,
    val incidentBin: Int,
) {
    companion object {
        /** Bins per day. */
        const val BINS_PER_DAY: Int = 8
    }
}

/** The action NightJar offers for the incident. [label] is null when no port gave the text. */
@Immutable
data class PrimaryActionItem(val featureId: String, val label: String?)

/**
 * One row of the raw event table.
 *
 * @property type the event type key, for example `security_mode_observed`, or [JOURNAL_APPLIED] and
 *   [JOURNAL_REVERTED] for a journal row. The screen turns it into words.
 * @property detail a fact of the row, for example the plain name of a change, or null.
 */
@Immutable
data class RawEvent(
    val atMs: Long,
    val source: EventSource,
    val type: String,
    val flagged: Boolean,
    val detail: String? = null,
) {
    companion object {
        /** The journal row of an applied change. */
        const val JOURNAL_APPLIED: String = "journal_applied"

        /** The journal row of a change that was put back. */
        const val JOURNAL_REVERTED: String = "journal_reverted"
    }
}

/** Where an event came from, as one word of the table. */
enum class EventSource { MODEM, ANDROID, APP, JOURNAL }

/** Which way a message of the sequence went. */
enum class MessageWay { PHONE_TO_CELL, CELL_TO_PHONE }

/** One message of the sequence chart. [type] is the event type key. */
@Immutable
data class SequenceMessage(val atMs: Long, val way: MessageWay, val type: String, val flagged: Boolean)

/**
 * The technical details of the incident.
 *
 * @property available false when this build has no event store.
 * @property events the modem events from the first to the last cited one, in order, and the journal
 *   rows of the incident, at most [MAX_ROWS]. Empty when the event store is not available.
 * @property moreRows how many rows the table leaves out after [MAX_ROWS].
 */
@Immutable
data class TechnicalDetails(
    val available: Boolean,
    val events: List<RawEvent>,
    val sequence: List<SequenceMessage>,
    val moreRows: Int = 0,
) {
    companion object {
        /** The most rows of the raw event table. */
        const val MAX_ROWS: Int = 200
    }
}

/** One incident, ready for the screen. */
@Immutable
data class IncidentDetail(
    val id: Long,
    val type: IncidentType,
    val verdict: Verdict,
    /** The SIM index, or null for an incident of the whole device. */
    val simIndex: Int?,
    /** The SIM that the action of the incident is for: the only SIM of the incident, else null (all SIMs). */
    val actionSimIndex: Int?,
    val startMs: Long,
    val endMs: Long,
    val open: Boolean,
    val foldCount: Int,
    val reasons: List<ReasonItem>,
    val steps: List<StepItem>,
    val cell: IncidentCell?,
    /** The journal change step of the incident, or null when NightJar changed nothing. */
    val change: StepItem?,
    val network: List<NetSpan>,
    /** Time ranges without encryption that the incident proves. Empty when it proves none. */
    val notEncrypted: List<LongRange>,
    val rate: RateHistory?,
    val primary: PrimaryActionItem?,
    /** The key of the check that owns the incident, for the mute sheet, or null. */
    val checkKey: String?,
    val userVerdict: UserVerdict,
    val technical: TechnicalDetails,
    /**
     * True for an incident that is a SIM setting, not an event of a cell: the SIM sends its identity
     * in clear. It has its own title and advice, no request rate, no cell and no cell action.
     */
    val simSetting: Boolean = false,
)

/** What happened to a user choice on the screen. */
enum class SaveState { IDLE, SAVING, SAVED, FAILED, UNAVAILABLE }

/** The state of the incident screen. */
sealed interface IncidentUiState {
    /** The incident is loading. */
    data object Loading : IncidentUiState

    /** No incident source on this build, or it failed. */
    data object Unavailable : IncidentUiState

    /** No incident has this ID, for example after the data was cleared. */
    data object NotFound : IncidentUiState

    /**
     * One incident.
     *
     * @property markSafe the state of "Mark as false alarm".
     * @property trust the state of the last write of the untrusted mark of the cell.
     * @property trustChoice what the user chose in this session: true marked, false cleared, null
     *   no choice yet, so the stored trust of the cell decides.
     * @property encryptedLogs true when the modem log of this phone is encrypted, so only message
     *   types are visible.
     */
    data class Ready(
        val detail: IncidentDetail,
        val zone: ZoneId,
        val nowMs: Long,
        val markSafe: SaveState,
        val trust: SaveState = SaveState.IDLE,
        val trustChoice: Boolean? = null,
        val encryptedLogs: Boolean = false,
    ) : IncidentUiState {
        /** True after the user marked this incident as a false alarm. */
        val markedFalseAlarm: Boolean
            get() = detail.userVerdict == UserVerdict.FALSE_ALARM || markSafe == SaveState.SAVED

        /** True while the cell of the incident is marked untrusted. */
        val cellUntrusted: Boolean
            get() = trustChoice ?: (detail.cell?.state == TowerState.UNTRUSTED)
    }
}
