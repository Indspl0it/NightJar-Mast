package dev.nightjar.mast.core.api.read

import dev.nightjar.mast.core.api.model.detection.IncidentId
import dev.nightjar.mast.core.api.model.detection.Verdict
import dev.nightjar.mast.core.api.model.detection.requireKnown
import dev.nightjar.mast.dal.api.plugin.SimSlot
import kotlinx.coroutines.flow.Flow
import nightjar.contract.v1.NetType

/**
 * The one verdict of the status screen, the widget and the status notification.
 *
 * @since apiLevel 1
 */
public interface VerdictFeed {
    /**
     * Emits the current status, then a new value each time it changes. The first value comes
     * without delay, also before the data sources send data (then [StatusSummary.monitoring] is
     * [MonitoringState.STARTING]).
     *
     * @since apiLevel 1
     */
    public fun status(): Flow<StatusSummary>
}

/**
 * The check families that the status screen lists. Each family groups the detectors that watch
 * one kind of risk. There are 9 families.
 *
 * Each family has a stable [key]. The key is the check ID in [dev.nightjar.mast.core.api.nav.Route.Check]
 * and in the mute of a family.
 *
 * @property key The stable lower-case ID of the family.
 * @since apiLevel 1
 */
public enum class CheckKind(public val key: String) {
    /** Is the connection encrypted? */
    ENCRYPTION("encryption"),

    /** Did the network type drop, for example from 5G to 2G? */
    NETWORK_TYPE("network"),

    /** Did the network ask for the SIM identity? */
    IDENTITY_REQUESTS("identity"),

    /** Did the network ask for the position of the phone? */
    LOCATION_REQUESTS("location"),

    /** Does the serving cell look real: seen before, a fitting position, a fitting band? */
    CELL_IDENTITY("cell"),

    /** Is the phone in service, and did the service change in a way that the user did not choose? */
    SERVICE("service"),

    /** Did the SIM, its apps or its voicemail change? */
    SIM("sim"),

    /** Is a call forwarded to another number? */
    CALL_FORWARDING("call-forwarding"),

    /** Does the modem behave as it should: restarts, fake-cell lists, unexpected resets? */
    MODEM("modem"),
    ;

    public companion object {
        /**
         * The family with this [key], or null when no family has it.
         *
         * @since apiLevel 1
         */
        public fun fromKey(key: String): CheckKind? = entries.firstOrNull { it.key == key }
    }
}

/**
 * The state of one check.
 *
 * @since apiLevel 1
 */
public enum class CheckState {
    /** The app could see the data for the check, and the check found nothing. */
    CLEAR,

    /** The check found something. The result has a verdict. */
    FLAGGED,

    /**
     * The app could not see the data for the check, for example because a data source is off.
     * This is not a clear result.
     */
    NOT_SEEN,
}

/**
 * The result of one check today, for one SIM or for all SIMs.
 *
 * @property kind The check.
 * @property state The state of the check. Only [CheckState.FLAGGED] has a [verdict].
 * @property verdict The verdict of the check. Set only when [state] is [CheckState.FLAGGED].
 * @property sim The SIM that the result is about, or null when it is about all SIMs.
 * @property incidentId The incident behind the verdict, or null when there is none.
 * @property atMs When the event happened, in UTC epoch milliseconds, or null.
 * @property durationMs How long the event lasted, in milliseconds, or null. For example, how long
 *   encryption was off.
 * @property fromNetType The network type before a drop, or null.
 * @property toNetType The network type after a drop, or null.
 * @since apiLevel 1
 */
public data class CheckSummary(
    public val kind: CheckKind,
    public val state: CheckState,
    public val verdict: Verdict? = null,
    public val sim: SimSlot? = null,
    public val incidentId: IncidentId? = null,
    public val atMs: Long? = null,
    public val durationMs: Long? = null,
    public val fromNetType: NetType? = null,
    public val toNetType: NetType? = null,
) {
    init {
        require((state == CheckState.FLAGGED) == (verdict != null)) {
            "Only a flagged check has a verdict: $state, $verdict"
        }
        require(sim == null || !sim.isDevice) { "Use a null SIM for a result about all SIMs." }
        requireKnown(fromNetType, "network type")
        requireKnown(toNetType, "network type")
        require(verdict != null || incidentId == null) { "A check with no verdict has no incident." }
        require(atMs == null || atMs >= 0) { "An event time cannot be negative: $atMs" }
        require(durationMs == null || durationMs >= 0) { "A duration cannot be negative: $durationMs" }
    }
}

/**
 * Everything that the status screen shows above the timeline.
 *
 * @property verdict The one verdict, or null when nothing needs attention. It is always at least as
 *   strong as the strongest check verdict, so the verdict agrees with the evidence. Null does not
 *   mean "safe" when [monitoring] is not [MonitoringState.LIVE] or a check is
 *   [CheckState.NOT_SEEN]: the screen then states what the app cannot see.
 * @property leadIncident The incident that the verdict is about, or null.
 * @property protectedByAction True when the app took a protective action for [leadIncident], for
 *   example it moved the SIM back to a safe network.
 * @property checks The check results. Each pair of check and SIM appears at most once, so a
 *   dual-SIM phone can show one row for each SIM.
 * @property sims The state of each SIM, each SIM at most once.
 * @property monitoring How well the app can see the modem now.
 * @property updatedMs When the status last changed, in UTC epoch milliseconds.
 * @since apiLevel 1
 */
public data class StatusSummary(
    public val verdict: Verdict?,
    public val leadIncident: IncidentId? = null,
    public val protectedByAction: Boolean = false,
    public val checks: List<CheckSummary>,
    public val sims: List<SimStatus>,
    public val monitoring: MonitoringState,
    public val updatedMs: Long,
) {
    init {
        require(verdict != null || leadIncident == null) { "A clear status has no lead incident." }
        require(leadIncident != null || !protectedByAction) { "A protective action needs an incident." }
        require(checks.map { it.kind to it.sim }.toSet().size == checks.size) {
            "Each check appears once for each SIM."
        }
        require(sims.map { it.sim }.toSet().size == sims.size) { "Each SIM appears once." }
        require(updatedMs >= 0) { "An update time cannot be negative: $updatedMs" }
        checks.forEach { check ->
            val checkVerdict = check.verdict ?: return@forEach
            require(verdict != null && !checkVerdict.isStrongerThan(verdict)) {
                "The verdict ($verdict) is weaker than the ${check.kind} check ($checkVerdict)."
            }
        }
    }
}

/**
 * Returns true when this verdict is stronger than [other]. A higher verdict code is stronger.
 */
internal fun Verdict.isStrongerThan(other: Verdict): Boolean = code > other.code
