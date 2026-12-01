package dev.nightjar.mast.alerts.state

import dev.nightjar.mast.alerts.content.SimChip
import dev.nightjar.mast.core.api.model.detection.Incident
import dev.nightjar.mast.core.api.model.detection.UserVerdict
import dev.nightjar.mast.core.api.model.detection.Verdict
import dev.nightjar.mast.core.api.model.policy.Level
import dev.nightjar.mast.core.api.model.policy.PolicyState
import dev.nightjar.mast.core.api.read.MonitoringState
import dev.nightjar.mast.core.api.read.SimStatus
import dev.nightjar.mast.dal.api.capability.Tier
import dev.nightjar.mast.dal.api.plugin.SimSlot
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onStart
import nightjar.contract.v1.NetType

/** The icon shape of the Status verdict. */
enum class VerdictShape {
    /** No open incident of the last 24 hours. */
    CIRCLE,

    /** The worst one is "suspicious", or "info". */
    TRIANGLE,

    /** The worst one is "threat". */
    BURST,

    /** The incidents are not known yet. Never shown as a circle. */
    UNKNOWN,
}

/** What the tile subtitle says, in order of priority. */
enum class ProtectionSubtitle {
    /** Monitoring is off. */
    MONITORING_OFF,

    /** Lockdown is on. */
    LOCKDOWN_ON,

    /** The level and the tier, for example "Prevent · T1". */
    LEVEL_AND_TIER,
}

/**
 * One SIM row of the protection state.
 *
 * @property netType the current network type, or null when not known.
 * @property verdict the worst open incident of the last 24 hours on this SIM, or null when there is
 *   none or when the incidents are not known ([ProtectionState.verdictKnown]).
 * @property level the effective protection level of the SIM, or null when not known.
 */
data class SimRow(
    val sim: SimSlot,
    val chip: SimChip,
    val netType: NetType?,
    val verdict: Verdict?,
    val level: Level?,
)

/**
 * The one protection state that the tile and the widget show.
 *
 * Unknown values stay unknown (null), and an unknown never reads as safe: the shape is never a
 * circle while the incidents are not known.
 *
 * @property verdict the worst open incident of the last 24 hours, or null (none, or not known).
 * @property verdictKnown false until the incidents are known.
 * @property level the weakest effective level over the SIMs, or [Level.LOCKDOWN] when a lockdown
 *   is on. Null when not known.
 * @property monitoring true while monitoring is on, false when off, null when not known.
 * @property health the health chip, or null when not known.
 */
data class ProtectionState(
    val verdict: Verdict?,
    val verdictKnown: Boolean,
    val shape: VerdictShape,
    val level: Level?,
    val tier: Tier?,
    val lockdown: Boolean,
    val monitoring: Boolean?,
    val health: MonitoringState?,
    val subtitle: ProtectionSubtitle,
    val sims: List<SimRow>,
)

/**
 * Combines the protection inputs into one [ProtectionState].
 *
 * The Status verdict follows the rule of the Status screen: the worst open incident whose last
 * activity is in the last 24 hours. An incident that gets older than 24 hours leaves the verdict
 * without another input change. No timer waits for that time. The state is worked out again from the
 * clock at each element of [rechecks]: the moments when a person can see it (the screen turns on,
 * the user unlocks the phone, the tile starts to listen, the widget updates) and the changes of the
 * wall clock or the time zone. Equal states are not emitted twice, and the flow is conflated, so a
 * burst of changes gives the newest state only.
 *
 * Each input may emit nothing for a while (for example a part that the app has not bound yet):
 * the state then shows that value as not known.
 *
 * @param openIncidents the open incidents.
 * @param policies the policy state of each SIM slot and of the device.
 * @param sims the status of each SIM.
 * @param tier the data-source tier.
 * @param monitoringOn true while monitoring is on.
 * @param health the monitoring health.
 * @param nowMs the wall clock.
 * @param rechecks emits at each moment that the state must be worked out again from the clock: the
 *   surface is seen, or the wall clock or the time zone changed.
 */
class ProtectionStateAggregator(
    private val openIncidents: Flow<List<Incident>>,
    private val policies: Flow<List<PolicyState>>,
    private val sims: Flow<List<SimStatus>>,
    private val tier: Flow<Tier?>,
    private val monitoringOn: Flow<Boolean>,
    private val health: Flow<MonitoringState>,
    private val nowMs: () -> Long,
    private val rechecks: Flow<Unit> = emptyFlow(),
) {
    private data class Inputs(
        val incidents: List<Incident>?,
        val policies: List<PolicyState>?,
        val sims: List<SimStatus>?,
        val tier: Tier?,
        val monitoring: Boolean?,
        val health: MonitoringState?,
    )

    /** The protection state. It emits a new value after each change and at each recheck. */
    fun state(): Flow<ProtectionState> {
        val first = combine(
            openIncidents.unknownFirst(),
            policies.unknownFirst(),
            sims.unknownFirst(),
            tier.onStart { emit(null) },
        ) { incidents, policyList, simList, currentTier ->
            Inputs(incidents, policyList, simList, currentTier, monitoring = null, health = null)
        }
        val second = combine(
            monitoringOn.unknownFirst(),
            health.unknownFirst(),
        ) { monitoring, chip -> monitoring to chip }
        // A recheck repeats the inputs, so the state is worked out again from the clock.
        return combine(first, second, rechecks.onStart { emit(Unit) }) { a, b, _ ->
            reduce(a.copy(monitoring = b.first, health = b.second), nowMs())
        }
            .distinctUntilChanged()
            .conflate()
    }

    private fun reduce(inputs: Inputs, now: Long): ProtectionState = Companion.reduce(
        incidents = inputs.incidents,
        policies = inputs.policies,
        sims = inputs.sims,
        tier = inputs.tier,
        monitoring = inputs.monitoring,
        health = inputs.health,
        nowMs = now,
    )

    companion object {
        /** The window of the Status verdict. */
        const val VERDICT_WINDOW_MS: Long = 24L * 60 * 60 * 1_000

        private fun <T> Flow<T>.unknownFirst(): Flow<T?> = map<T, T?> { it }.onStart { emit(null) }

        /** The worst verdict of the open [incidents] active in the 24 hours before [nowMs], for [sim] or all. */
        fun worstVerdict(incidents: List<Incident>, nowMs: Long, sim: SimSlot? = null): Verdict? {
            val since = nowMs - VERDICT_WINDOW_MS
            return incidents.asSequence()
                .filter { it.open && it.userVerdict != UserVerdict.FALSE_ALARM && it.endEpochMs >= since }
                .filter { sim == null || sim in it.sims }
                .map { it.verdict }
                .maxByOrNull { it.code }
        }

        /** The shape of [verdict]; [VerdictShape.UNKNOWN] when the incidents are not [known]. */
        fun shape(verdict: Verdict?, known: Boolean): VerdictShape = when {
            !known -> VerdictShape.UNKNOWN
            verdict == null -> VerdictShape.CIRCLE
            verdict == Verdict.LIKELY_ATTACK -> VerdictShape.BURST
            else -> VerdictShape.TRIANGLE
        }

        /** The chip token of [sim]. */
        fun chip(sim: SimSlot): SimChip = when (sim.index) {
            0 -> SimChip.SIM_1
            1 -> SimChip.SIM_2
            else -> SimChip.OTHER_SIM
        }

        /** Builds the state from one set of inputs. Null inputs are not known. */
        @Suppress("LongParameterList")
        fun reduce(
            incidents: List<Incident>?,
            policies: List<PolicyState>?,
            sims: List<SimStatus>?,
            tier: Tier?,
            monitoring: Boolean?,
            health: MonitoringState?,
            nowMs: Long,
        ): ProtectionState {
            val known = incidents != null
            val verdict = incidents?.let { worstVerdict(it, nowMs) }
            val lockdown = policies.orEmpty().any { it.lockdown != null }
            val level = when {
                policies == null -> null
                lockdown -> Level.LOCKDOWN
                else -> policies.filterNot { it.sim.isDevice }.ifEmpty { policies }
                    .minByOrNull { it.effectiveLevel.ordinal }?.effectiveLevel
            }
            val subtitle = when {
                monitoring == false -> ProtectionSubtitle.MONITORING_OFF
                lockdown -> ProtectionSubtitle.LOCKDOWN_ON
                else -> ProtectionSubtitle.LEVEL_AND_TIER
            }
            val devicePolicy = policies?.firstOrNull { it.sim.isDevice }
            val rows = sims.orEmpty().sortedBy { it.sim.index }.map { status ->
                val simPolicy = policies?.firstOrNull { it.sim == status.sim } ?: devicePolicy
                val simLevel = if (devicePolicy?.lockdown != null) Level.LOCKDOWN else simPolicy?.effectiveLevel
                SimRow(
                    sim = status.sim,
                    chip = chip(status.sim),
                    netType = status.netType,
                    verdict = incidents?.let { worstVerdict(it, nowMs, status.sim) },
                    level = simLevel,
                )
            }
            return ProtectionState(
                verdict = verdict,
                verdictKnown = known,
                shape = shape(verdict, known),
                level = level,
                tier = tier,
                lockdown = lockdown,
                monitoring = monitoring,
                health = health,
                subtitle = subtitle,
                sims = rows,
            )
        }
    }
}
