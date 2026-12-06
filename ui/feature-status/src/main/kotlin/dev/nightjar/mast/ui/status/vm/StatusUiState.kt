package dev.nightjar.mast.ui.status.vm

import dev.nightjar.mast.core.api.model.detection.IncidentId
import dev.nightjar.mast.core.api.model.detection.Verdict
import dev.nightjar.mast.core.api.model.tower.TowerState
import dev.nightjar.mast.core.api.read.CheckKind
import dev.nightjar.mast.core.api.read.MonitoringPart
import dev.nightjar.mast.core.api.read.MonitoringState
import dev.nightjar.mast.core.api.read.ProblemAction
import dev.nightjar.mast.core.api.read.SourceState
import dev.nightjar.mast.dal.api.plugin.SimSlot
import dev.nightjar.mast.ui.design.chart.core.ChartNetworkType
import dev.nightjar.mast.ui.design.component.verdict.SimBar
import java.time.LocalDate

/**
 * What the Status screen shows. One state per screen:
 * - [Loading]: the first read is not done.
 * - [Unavailable]: there is no verdict source, so there is no result. It never reads as all clear.
 * - [Attack], [Watch], [Clear]: the verdict of the strongest open check. [Clear] also covers a phone
 *   that is starting, limited, has no SIM, or is not watched. The hero then names that state.
 */
sealed interface StatusUiState {
    data object Loading : StatusUiState

    data class Unavailable(val health: HealthLine) : StatusUiState

    data class Attack(override val body: StatusBody) : StatusUiState, WithBody

    data class Watch(override val body: StatusBody) : StatusUiState, WithBody

    data class Clear(override val body: StatusBody) : StatusUiState, WithBody
}

/** A state that carries a [StatusBody]. */
interface WithBody {
    val body: StatusBody
}

/** The state of one check tile. [OFF] means every detector of the family is switched off. */
enum class CheckLineState {
    CLEAR,
    FLAGGED,
    UNKNOWN,
    OFF,
}

/** One check family on the Status screen. */
data class CheckLine(
    val kind: CheckKind,
    val state: CheckLineState,
    val verdict: Verdict? = null,
    val sim: SimSlot? = null,
    val incidentId: IncidentId? = null,
    val atMs: Long? = null,
    val durationMs: Long? = null,
    val from: ChartNetworkType? = null,
    val to: ChartNetworkType? = null,
    val simCount: Int = 0,
    val commonNetType: ChartNetworkType? = null,
)

/** One reason of a flagged hero: the check, when it started, and the network type it moved to. */
data class HeroReason(
    val kind: CheckKind,
    val atMs: Long?,
    val to: ChartNetworkType? = null,
)

/**
 * The cause that the hero names while some monitoring parts fail. [part] is the first failing part,
 * and [failing] holds every failing part, for the meter of the hero. Null [part] means the part is
 * not known.
 */
data class BlindCause(
    val kind: BlindCauseKind,
    val sinceMs: Long?,
    val action: ProblemAction,
    val part: MonitoringPart? = null,
    val failing: Set<MonitoringPart> = emptySet(),
)

/** The causes of a stopped monitoring that the hero can name. */
enum class BlindCauseKind {
    ROOT_NOT_GRANTED,
    LINK_DOWN,
    STOPPED,
    FAILED_TO_START,
    NO_DATA,
    PARTLY_FAILING,
    UNKNOWN,
}

/** The sentence under the hero word. */
sealed interface HeroSentence {
    /** A flagged check. [sim] is the SIM when all reasons are on one SIM. */
    data class Flagged(val sim: Int?, val reasons: List<HeroReason>, val protected: Boolean) : HeroSentence

    /** Nothing flagged and the modem is read. */
    data class Quiet(
        val simCount: Int,
        val allEncrypted: Boolean?,
        val netType: ChartNetworkType?,
        val checkedMs: Long,
    ) : HeroSentence

    /** Nothing flagged on a phone without Root: only Android signals are read. */
    data class AndroidOnly(val checkedMs: Long) : HeroSentence

    data object Starting : HeroSentence

    /** Some parts of the monitoring fail. [cause] is the typed problem, or null when none is known. */
    data class Partial(val cause: BlindCause?) : HeroSentence

    /** No SIM is in the phone. */
    data object NoSim : HeroSentence
}

/** One SIM row of the Status screen. [state] is null when the phone does not know the serving cell. */
data class SimLine(
    val sim: SimSlot,
    val number: Int,
    val carrier: String?,
    val netType: ChartNetworkType?,
    val encrypted: Boolean?,
    val inService: Boolean,
    val subId: Int?,
    val dbm: Int? = null,
    val bars: List<SimBar> = emptyList(),
    val cell: CellLabel? = null,
    val state: TowerState? = null,
    val stale: Boolean = false,
)

/** How a cell is named in a row: its global ID when decoded, else its PCI. */
data class CellLabel(val id: Long?, val pci: Int?)

/** The latest radio reading of one SIM, built from the live feed and the last hour of samples. */
data class SimRadio(
    val dbm: Int?,
    val bars: List<SimBar>,
    val cellKey: String?,
    val state: TowerState?,
    val stale: Boolean,
)

/** One change type that the Guard row names. */
enum class GuardFactKind {
    NETWORK_2G_OFF,
    NETWORK_3G_OFF,
    REQUIRE_ENCRYPTION,
    WIFI_CALLING_OFF,
}

/** [sims] holds the SIM numbers (from 1). It is empty when the fact holds on every SIM. */
data class GuardFact(val kind: GuardFactKind, val sims: List<Int> = emptyList())

/**
 * The Guard row: what is applied now. [lockdown] switches the row title to Lockdown. [needsRoot] is
 * true on a phone where NightJar cannot change settings.
 */
data class GuardLine(
    val facts: List<GuardFact>,
    val applied: Int,
    val held: Int,
    val failed: Int,
    val lockdown: Boolean = false,
    val needsRoot: Boolean = false,
)

/** One network span in a week lane. A null [netType] is a span with an unknown network type. */
data class LaneSegment(val startMs: Long, val endMs: Long, val netType: ChartNetworkType?)

/** One incident mark on a week row. */
data class WeekMark(val atMs: Long, val verdict: Verdict)

/**
 * One day of the last-7-days chart. [observedUntilMs] is set on today only: the chart shades the rest
 * of the day.
 */
data class WeekDayLine(
    val date: LocalDate,
    val lanes: List<List<LaneSegment>>,
    val marks: List<WeekMark>,
    val changes: List<Long>,
    val observedUntilMs: Long?,
)

/** The facts under the week chart. A zero count is not shown. */
data class WeekFacts(val incidents: Int, val twoGMs: Long, val cells: Int)

/** The last 7 days, today first. */
data class WeekSummary(val rows: List<WeekDayLine>, val facts: WeekFacts) {
    companion object {
        val EMPTY = WeekSummary(emptyList(), WeekFacts(0, 0L, 0))
    }
}

/** The monitoring part of the health feed, for the pill and the hero. */
data class HealthLine(val monitoring: MonitoringState?, val modem: SourceState?)

/**
 * Everything that the Status screen draws apart from the banner and contribution slots.
 *
 * @property modemLogsEncrypted true when the modem logs of this phone are encrypted: a SIM with an
 *   unseen cipher then reads "Modem logs encrypted", a neutral fact.
 */
data class StatusBody(
    val verdict: Verdict?,
    val monitoring: MonitoringState,
    val leadIncident: IncidentId?,
    val protectedByAction: Boolean,
    val sentence: HeroSentence,
    val checks: List<CheckLine>,
    val sims: List<SimLine>,
    val guard: GuardLine?,
    val week: WeekSummary,
    val todayDate: LocalDate,
    val health: HealthLine,
    val updatedMs: Long,
    val nowMs: Long,
    val modemLogsEncrypted: Boolean = false,
)
