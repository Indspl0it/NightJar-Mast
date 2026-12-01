package dev.nightjar.mast.core.api.read

import dev.nightjar.mast.core.api.model.detection.Incident
import dev.nightjar.mast.core.api.model.detection.Verdict
import kotlinx.coroutines.flow.Flow

/**
 * Live incident changes for notifications and the widget.
 *
 * @since apiLevel 1
 */
public interface IncidentStream {
    /**
     * Emits each incident change as it happens. The flow is hot and does not replay: a collector
     * gets only the changes after it starts to collect. After a restart, use [IncidentReader] to
     * read the incidents that are still open.
     *
     * @since apiLevel 1
     */
    public fun updates(): Flow<IncidentUpdate>
}

/**
 * The kind of change to one incident.
 *
 * @since apiLevel 1
 */
public enum class IncidentChange {
    /** Correlation opened a new incident. */
    OPENED,

    /** A new finding folded into the incident, or its verdict changed. */
    UPDATED,

    /** The incident closed. No more findings fold into it. */
    CLOSED,
}

/**
 * One change to one incident.
 *
 * @property incident The incident after the change.
 * @property change The kind of change.
 * @property previousVerdict The verdict before the change. Null for [IncidentChange.OPENED].
 * @since apiLevel 1
 */
public data class IncidentUpdate(
    public val incident: Incident,
    public val change: IncidentChange,
    public val previousVerdict: Verdict? = null,
) {
    init {
        require((change == IncidentChange.OPENED) == (previousVerdict == null)) {
            "Only a new incident has no previous verdict."
        }
        require(change != IncidentChange.CLOSED || !incident.open) {
            "A closed incident cannot be open."
        }
    }

    /**
     * True when the change made the verdict stronger, or opened a new incident. A notification
     * shows only these changes.
     *
     * @since apiLevel 1
     */
    public val raisedVerdict: Boolean
        get() {
            val before = previousVerdict ?: return true
            return incident.verdict.isStrongerThan(before)
        }
}
