package dev.nightjar.mast.ui.health.vm

import dev.nightjar.mast.core.api.read.HealthStatus
import dev.nightjar.mast.core.api.read.MonitoringPart
import dev.nightjar.mast.core.api.read.ProblemCause
import dev.nightjar.mast.core.api.read.SourceHealth
import dev.nightjar.mast.core.api.read.SourceState
import dev.nightjar.mast.dal.api.provider.extra.HookState
import dev.nightjar.mast.ui.health.state.lsposed.LsposedRowState
import dev.nightjar.mast.ui.health.state.lsposed.lsposedRowState

/** The health source of the boot module. Live while the module is active. The health feed names it. */
const val SOURCE_BOOT_MODULE: String = "boot_module"

/** The health source of the LSPosed hook. Live while the phone process is linked. The health feed names it. */
const val SOURCE_HOOK: String = "lsposed_hook"

/**
 * The problems of [status] for the Problems block. A part is a problem only on proof: the health
 * feed lists a problem only for a part that should run and does not. Unknown, not visible and not
 * available give no problem. A null status gives none.
 */
fun problemsOf(status: HealthStatus?): List<ProblemUi> = status?.problems.orEmpty()
    .sortedBy { it.part.ordinal }
    .map { ProblemUi(it.part, it.cause, it.sinceMs, it.action) }

/**
 * The three steps of access.
 *
 * - Root is granted while the bridge runs (it is a root process). It is not granted when the feed
 *   lists a root problem or the root source says it is missing. Anything else is not known.
 * - The boot module is installed or not installed only when the health feed has its source. No source
 *   reads not known, never "not installed".
 * - LSPosed reads the hook channel state when [hook] is known, else the hook source of the feed. No
 *   state reads null (not known), which is neutral.
 *
 * @param rootMissing True when the root source says that root was refused or revoked.
 * @param hook The state of the hook channel, or null when the channel has no state.
 */
fun accessOf(status: HealthStatus?, rootMissing: Boolean, hook: HookState?): AccessUi {
    val rootProblem = status?.problems.orEmpty().any {
        it.part == MonitoringPart.ROOT && it.cause == ProblemCause.NOT_GRANTED
    }
    val root = when {
        rootMissing || rootProblem -> RootAccess.NOT_GRANTED
        status != null && (status.bridge == SourceState.LIVE || status.bridge == SourceState.DEGRADED) -> RootAccess.GRANTED
        else -> RootAccess.NOT_KNOWN
    }
    val boot = when (status?.sources.orEmpty().firstOrNull { it.sourceId == SOURCE_BOOT_MODULE }?.state) {
        SourceState.LIVE, SourceState.DEGRADED -> BootModuleAccess.INSTALLED
        SourceState.OFF -> BootModuleAccess.NOT_INSTALLED
        else -> BootModuleAccess.NOT_KNOWN
    }
    val lsposed = if (hook != null) {
        lsposedRowState(hook)
    } else {
        when (status?.sources.orEmpty().firstOrNull { it.sourceId == SOURCE_HOOK }?.state) {
            SourceState.LIVE -> LsposedRowState.ACTIVE
            SourceState.DEGRADED -> LsposedRowState.DEGRADED
            SourceState.OFF -> LsposedRowState.NOT_ACTIVE
            else -> null
        }
    }
    return AccessUi(root, boot, lsposed)
}

/**
 * The part that the registry component [sourceId] belongs to, or null when the component is no
 * part of the list (an advisory component, the hook and the boot module have their own rows). It
 * uses the same kinds as the health feed: the text before the first `@` or `:`.
 */
fun partOfSource(sourceId: String): MonitoringPart? = when (sourceId.substringBefore('@').substringBefore(':')) {
    "correlator" -> MonitoringPart.CORRELATOR
    "diag_stream", "log_mask", "f3_decoder", "qdb" -> MonitoringPart.MODEM_LOGS
    "qmi" -> MonitoringPart.MODEM_LINK
    "recorder", "ring_buffer" -> MonitoringPart.STORE
    "detector_scheduler", "analyzer" -> MonitoringPart.CHECKS
    "policy.place", "policy.reconcile", "policy.reconcile.actions", "policy.reconcile.paused" -> MonitoringPart.PROTECTION
    "monitoring_service" -> MonitoringPart.SERVICE
    else -> null
}

/**
 * The parts that have a source row, from [status], in part order. A part that has no component in
 * the feed has no row. The bridge reads the bridge state. The modem logs read their components, and
 * the modem data state when no component exists. A part with several components reads the worst
 * state: degraded, then off, then live, then not available, then unknown.
 */
fun partsOf(status: HealthStatus?): List<PartUi> {
    if (status == null) return emptyList()
    val byPart = LinkedHashMap<MonitoringPart, MutableList<SourceState>>()
    status.sources.forEach { source: SourceHealth ->
        val part = partOfSource(source.sourceId) ?: return@forEach
        byPart.getOrPut(part) { mutableListOf() } += source.state
    }
    byPart.getOrPut(MonitoringPart.MODEM_LOGS) { mutableListOf() }.takeIf { it.isEmpty() }?.add(status.modemData)
    val rows = byPart.map { (part, states) -> PartUi(part, worst(states)) }.toMutableList()
    rows += PartUi(MonitoringPart.BRIDGE, status.bridge)
    return rows.sortedBy { it.part.ordinal }
}

private fun worst(states: List<SourceState>): SourceState = listOf(
    SourceState.DEGRADED,
    SourceState.OFF,
    SourceState.LIVE,
    SourceState.NOT_AVAILABLE,
).firstOrNull { it in states } ?: SourceState.UNKNOWN
