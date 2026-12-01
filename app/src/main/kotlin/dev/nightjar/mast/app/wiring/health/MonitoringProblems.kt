package dev.nightjar.mast.app.wiring.health

import dev.nightjar.mast.app.wiring.detection.DetectionRuntime
import dev.nightjar.mast.app.wiring.monitoring.MonitoringServiceWiringModule
import dev.nightjar.mast.core.api.read.MonitoringPart
import dev.nightjar.mast.core.api.read.MonitoringProblem
import dev.nightjar.mast.core.api.read.ProblemAction
import dev.nightjar.mast.core.api.read.ProblemCause
import dev.nightjar.mast.core.api.read.SourceState
import dev.nightjar.mast.core.api.service.detection.BlindSpot
import dev.nightjar.mast.core.api.service.detection.PipelineHealth
import dev.nightjar.mast.recorder.budget.PinnedDataHealth
import java.util.concurrent.atomic.AtomicReference

/**
 * Turns the registry states into the typed problems of the health status.
 *
 * A problem exists only on proof of a fault in something that should run. These states are never a
 * problem: unknown, not available on this phone, a part that is off by the user's choice, a part
 * that is still connecting, an optional part that is not installed (boot module, LSPosed hook), and
 * the advisory components ([ADVISORY_COMPONENTS]).
 *
 * The rules stay in line with `RegistryHealthFeed.monitoringState`: a problem row never shows while
 * the monitoring state reads live because of that same part.
 */
internal object MonitoringProblems {

    /** The source ID of the boot module in the health sources. Live when it is active. */
    const val SOURCE_BOOT_MODULE: String = "boot_module"

    /** The source ID of the LSPosed hook in the health sources. Live when the phone process is linked. */
    const val SOURCE_HOOK: String = "lsposed_hook"

    /**
     * Components that warn but never mean that monitoring is impaired. The saved incident data above
     * its limit is one: the Health screen shows a row for it, and the monitoring state ignores it.
     */
    val ADVISORY_COMPONENTS: Set<String> = setOf(PinnedDataHealth.COMPONENT)

    /**
     * One proved fault of one part. [evidenceMs] is the earliest proof of when it began (last data time,
     * or the time the registry first saw the component not live), or null.
     */
    data class Fault(
        val part: MonitoringPart,
        val cause: ProblemCause,
        val action: ProblemAction,
        val evidenceMs: Long? = null,
    )

    /**
     * The proved faults in [statuses], at most one for each part, in part order.
     *
     * - Root: the bridge reports that root is not available.
     * - Bridge: the bridge is down, or Android or the root manager refused it. A bridge that is still
     *   connecting is not a fault. A bridge that the user stopped is Not watching by choice: no row.
     * - Modem link: the bridge runs but the modem data is off, or it came through partly.
     * - Any other part: see [judge]. Checks are the detector scheduler and analyzers, protection is
     *   the policy components. A degraded part still runs and reads [ProblemCause.PARTLY_FAILING].
     *
     * The evidence time of a fault is the earlier of the component's last data time and the time the
     * registry first saw the component not live ([spots]). The registry records that time when the
     * report arrives, also while no screen collects the health, so a row can say when the fault began.
     */
    fun faultsOf(statuses: Map<String, PipelineHealth>, spots: List<BlindSpot> = emptyList()): List<Fault> {
        val found = LinkedHashMap<MonitoringPart, Fault>()
        val spotSince = spots.associate { it.component to it.sinceMs }
        val bridge = statuses[BridgeHealthSources.BRIDGE]
        val modem = statuses[BridgeHealthSources.MODEM_DATA]
        val bridgeSince = evidenceOf(BridgeHealthSources.BRIDGE, bridge, spotSince)

        if (bridge != null) {
            when {
                bridge.state == SourceState.NOT_AVAILABLE && bridge.reasonKey == BridgeHealthSources.REASON_BRIDGE_NO_ROOT ->
                    found[MonitoringPart.ROOT] =
                        Fault(MonitoringPart.ROOT, ProblemCause.NOT_GRANTED, ProblemAction.GRANT_ROOT, bridgeSince)
                bridge.state == SourceState.OFF && bridge.reasonKey == BridgeHealthSources.REASON_BRIDGE_REFUSED ->
                    found[MonitoringPart.BRIDGE] = Fault(
                        MonitoringPart.BRIDGE, ProblemCause.FAILED_TO_START, ProblemAction.RESTART_MONITORING, bridgeSince,
                    )
                // The user stopped the monitor: Not watching by choice, no row.
                bridge.state == SourceState.OFF && bridge.reasonKey == BridgeHealthSources.REASON_BRIDGE_STOPPED -> Unit
                bridge.state == SourceState.OFF && bridge.reasonKey != BridgeHealthSources.REASON_BRIDGE_CONNECTING ->
                    found[MonitoringPart.BRIDGE] = Fault(
                        MonitoringPart.BRIDGE, ProblemCause.STOPPED, ProblemAction.RESTART_MONITORING, bridgeSince,
                    )
                bridge.state == SourceState.DEGRADED ->
                    found[MonitoringPart.BRIDGE] = Fault(
                        MonitoringPart.BRIDGE, ProblemCause.PARTLY_FAILING, ProblemAction.RESTART_MONITORING, bridgeSince,
                    )
            }
        }
        if (bridge?.state == SourceState.LIVE && modem != null) {
            val modemSince = evidenceOf(BridgeHealthSources.MODEM_DATA, modem, spotSince)
            when (modem.state) {
                SourceState.OFF -> found[MonitoringPart.MODEM_LINK] =
                    Fault(MonitoringPart.MODEM_LINK, ProblemCause.LINK_DOWN, ProblemAction.RESTART_MODEM, modemSince)
                SourceState.DEGRADED -> found[MonitoringPart.MODEM_LINK] =
                    Fault(MonitoringPart.MODEM_LINK, ProblemCause.PARTLY_FAILING, ProblemAction.RESTART_MODEM, modemSince)
                else -> Unit
            }
        }
        val modemLive = modem?.state == SourceState.LIVE
        for ((id, health) in statuses.entries.sortedBy { it.key }) {
            val judged = judge(id, health, modemLive) ?: continue
            found.putIfAbsent(
                judged.first,
                Fault(judged.first, judged.second, actionOf(judged.first), evidenceOf(id, health, spotSince)),
            )
        }
        return found.values.sortedBy { it.part.ordinal }
    }

    /**
     * The part and cause when component [id] in state [health] is proof of a fault, or null.
     *
     * - A degraded component still runs: [ProblemCause.PARTLY_FAILING].
     * - An off component is judged only where off is never the user's choice or a limit of the phone:
     *   - the DIAG stream while the modem data is live ([modemLive]): the stream is lost,
     *     [ProblemCause.STOPPED]. A stream that another tool of the user holds is neutral;
     *   - the store: [ProblemCause.STOPPED];
     *   - the detector scheduler: the checks did not load, [ProblemCause.FAILED_TO_START]. An analyzer
     *     that is off after it failed too often: the other checks still run, [ProblemCause.PARTLY_FAILING];
     *   - the monitoring service when Android refused or stopped it: [ProblemCause.FAILED_TO_START]
     *     or [ProblemCause.STOPPED]. Switched off by the user: neutral.
     * - Never judged when off: the log mask (it says only whether a mask set was handed over), the qdb
     *   (a missing qdb is a limit of the firmware), the hook (a kill switch), the protection parts and
     *   the bridge parts (they have their own sources).
     * - Neutral, never judged: encrypted modem logs, no DIAG on this phone (the modem data is not
     *   live then), unknown, not available, advisory components.
     */
    fun judge(id: String, health: PipelineHealth, modemLive: Boolean): Pair<MonitoringPart, ProblemCause>? {
        if (id in ADVISORY_COMPONENTS || id == BridgeHealthSources.BRIDGE || id == BridgeHealthSources.MODEM_DATA) return null
        if (id == MonitoringServiceWiringModule.HEALTH_COMPONENT) return judgeService(health)
        val part = partOf(id) ?: return null
        return when (health.state) {
            SourceState.DEGRADED -> part to ProblemCause.PARTLY_FAILING
            SourceState.OFF -> when {
                isNeutralReason(health.reasonKey) -> null
                kindOf(id) == DIAG_STREAM_KIND -> if (modemLive) part to ProblemCause.STOPPED else null
                part == MonitoringPart.STORE -> part to ProblemCause.STOPPED
                id == DetectionRuntime.HEALTH_COMPONENT -> part to ProblemCause.FAILED_TO_START
                part == MonitoringPart.CHECKS -> part to ProblemCause.PARTLY_FAILING
                else -> null
            }
            else -> null
        }
    }

    /** The monitoring service should run: refused or stopped by Android is a fault, switched off is not. */
    private fun judgeService(health: PipelineHealth): Pair<MonitoringPart, ProblemCause>? = when {
        health.state != SourceState.OFF -> null
        health.reasonKey == MonitoringServiceWiringModule.REASON_REFUSED ->
            MonitoringPart.SERVICE to ProblemCause.FAILED_TO_START
        health.reasonKey == MonitoringServiceWiringModule.REASON_STOPPED ->
            MonitoringPart.SERVICE to ProblemCause.STOPPED
        else -> null
    }

    /** True when an off or degraded component is proof of a fault: the same rule as the monitoring state. */
    fun isFault(id: String, health: PipelineHealth, modemLive: Boolean): Boolean =
        (health.state == SourceState.DEGRADED && id !in ADVISORY_COMPONENTS) || judge(id, health, modemLive) != null

    /**
     * Encrypted modem logs and a phone without DIAG are limits of the phone, and modem logs that
     * another tool of the user holds are the user's choice: not faults.
     */
    private fun isNeutralReason(reasonKey: String?): Boolean =
        reasonKey != null &&
            (reasonKey.contains("encrypt") || reasonKey.contains("no_diag") || reasonKey == REASON_LOGS_IN_OTHER_TOOL)

    /** The earlier of the last data time of [health] and the registry's not-live time of [id], or null. */
    private fun evidenceOf(id: String, health: PipelineHealth?, spotSince: Map<String, Long>): Long? {
        val times = listOfNotNull(health?.lastDataMs, spotSince[id])
        return times.minOrNull()
    }

    /** The part of the component [id], or null when the component is no part of the list. */
    fun partOf(id: String): MonitoringPart? {
        return when (kindOf(id)) {
            CORRELATOR_COMPONENT -> MonitoringPart.CORRELATOR
            "diag_stream", "log_mask", "f3_decoder", "qdb" -> MonitoringPart.MODEM_LOGS
            "qmi" -> MonitoringPart.MODEM_LINK
            "recorder", "ring_buffer" -> MonitoringPart.STORE
            "hook" -> MonitoringPart.HOOK
            "detector_scheduler", "analyzer" -> MonitoringPart.CHECKS
            "policy.place", "policy.reconcile", "policy.reconcile.actions", "policy.reconcile.paused" ->
                MonitoringPart.PROTECTION
            // A health event of the bridge itself has the key "bridge@<sim>" or "bridge:<id>".
            "ipc", BridgeHealthSources.BRIDGE -> MonitoringPart.BRIDGE
            else -> null
        }
    }

    /** The component kind of the registry ID [id]: the part before the component ID and the SIM slot. */
    private fun kindOf(id: String): String = id.substringBefore('@').substringBefore(':')

    /** The one action for a part that is degraded while its own source runs. */
    fun actionOf(part: MonitoringPart): ProblemAction = when (part) {
        MonitoringPart.ROOT -> ProblemAction.GRANT_ROOT
        MonitoringPart.BRIDGE, MonitoringPart.CORRELATOR, MonitoringPart.MODEM_LOGS,
        MonitoringPart.CHECKS, MonitoringPart.PROTECTION, MonitoringPart.SERVICE,
        -> ProblemAction.RESTART_MONITORING
        MonitoringPart.MODEM_LINK -> ProblemAction.RESTART_MODEM
        MonitoringPart.STORE, MonitoringPart.HOOK, MonitoringPart.BOOT_MODULE -> ProblemAction.NONE
    }

    /** The registry ID of the correlator. A copy of the pipeline constant, so this file needs no replay import. */
    private const val CORRELATOR_COMPONENT: String = "correlator"

    /** The component kind of the DIAG stream that the bridge reports. */
    private const val DIAG_STREAM_KIND: String = "diag_stream"

    /** The reason key of modem logs that another tool holds (bridge detail `log_in_use_by_other_tool`). */
    private const val REASON_LOGS_IN_OTHER_TOOL: String = "health_detail_log_in_use_by_other_tool"
}

/** The problems and the monitoring start time that the tracker settled for one registry state. */
internal data class ResolvedProblems(
    val problems: List<MonitoringProblem>,
    val monitoringSinceMs: Long?,
)

/**
 * Remembers when each problem began and when monitoring started, so a row can say "since 13:40".
 *
 * - A problem began when the tracker first saw its part with that cause, or at the evidence time of
 *   the fault ([MonitoringProblems.Fault.evidenceMs]), when that is earlier. It keeps that time while the same cause lasts. When the cause
 *   changes or the part recovers, the time is dropped.
 * - Monitoring started when the bridge became live. It stays set when the bridge drops, and moves to
 *   the next live moment. It is null until the bridge is live once in this process.
 * - `RegistryHealthFeed.start` resolves at each registry change for the life of the process, so both
 *   times are right also when no screen collected the health at that moment.
 *
 * The state is one immutable value in an atomic reference, so several collectors can resolve at once
 * without a lock. Nothing runs on a timer.
 */
internal class ProblemTracker(private val wallMs: () -> Long) {

    private data class Held(val cause: ProblemCause, val sinceMs: Long)

    private data class Tracked(
        val held: Map<MonitoringPart, Held> = emptyMap(),
        val startedMs: Long? = null,
        val bridgeLive: Boolean = false,
    )

    private val state = AtomicReference(Tracked())

    /** Settles [faults] and the bridge state ([bridgeLive]) into the problems and the start time. */
    fun resolve(faults: List<MonitoringProblems.Fault>, bridgeLive: Boolean): ResolvedProblems {
        while (true) {
            val current = state.get()
            val now = wallMs().coerceAtLeast(0L)
            val held = faults.associate { fault ->
                val kept = current.held[fault.part]?.takeIf { it.cause == fault.cause }
                fault.part to (kept ?: Held(fault.cause, minOf(fault.evidenceMs ?: now, now).coerceAtLeast(0L)))
            }
            val started = if (bridgeLive && !current.bridgeLive) now else current.startedMs
            val next = Tracked(held, started, bridgeLive)
            if (state.compareAndSet(current, next)) {
                val problems = faults.map { fault ->
                    MonitoringProblem(fault.part, fault.cause, held.getValue(fault.part).sinceMs, fault.action)
                }
                return ResolvedProblems(problems, started)
            }
        }
    }
}
