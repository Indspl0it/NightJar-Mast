package dev.nightjar.mast.ui.status.ui

import android.content.Context
import android.text.format.DateFormat
import androidx.annotation.StringRes
import androidx.compose.runtime.Composable
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import dev.nightjar.mast.core.api.model.detection.Verdict
import dev.nightjar.mast.core.api.nav.Route
import dev.nightjar.mast.core.api.read.CheckKind
import dev.nightjar.mast.core.api.read.MonitoringState
import dev.nightjar.mast.core.api.read.ProblemAction
import dev.nightjar.mast.core.api.read.TowerTrust
import dev.nightjar.mast.ui.design.chart.core.ChartNetworkType
import dev.nightjar.mast.ui.design.component.verdict.CheckStatus
import dev.nightjar.mast.ui.design.component.verdict.HeroState
import dev.nightjar.mast.ui.design.component.verdict.Monitoring
import dev.nightjar.mast.ui.design.component.verdict.VerdictLevel
import dev.nightjar.mast.ui.status.R
import dev.nightjar.mast.ui.status.vm.BlindCause
import dev.nightjar.mast.ui.status.vm.BlindCauseKind
import dev.nightjar.mast.ui.status.vm.CellLabel
import dev.nightjar.mast.ui.status.vm.CheckLine
import dev.nightjar.mast.ui.status.vm.CheckLineState
import dev.nightjar.mast.ui.status.vm.GuardFact
import dev.nightjar.mast.ui.status.vm.GuardFactKind
import dev.nightjar.mast.ui.status.vm.GuardLine
import dev.nightjar.mast.ui.status.vm.HeroReason
import dev.nightjar.mast.ui.status.vm.HeroSentence
import dev.nightjar.mast.ui.status.vm.StatusUiState
import dev.nightjar.mast.ui.status.vm.WeekFacts
import dev.nightjar.mast.ui.status.vm.WithBody
import java.time.ZoneId
import java.util.Date
import java.util.TimeZone

fun verdictLevel(verdict: Verdict?): VerdictLevel? = verdict?.let { VerdictLevel.fromCode(it.code) }

fun monitoring(state: MonitoringState?): Monitoring = when (state) {
    MonitoringState.LIVE -> Monitoring.Live
    MonitoringState.DEGRADED -> Monitoring.Degraded
    MonitoringState.BLIND -> Monitoring.Blind
    MonitoringState.STARTING, null -> Monitoring.Starting
}

fun checkStatus(line: CheckLine): CheckStatus = when (line.state) {
    CheckLineState.CLEAR -> CheckStatus.Clear
    CheckLineState.FLAGGED -> verdictLevel(line.verdict)?.let { CheckStatus.Flagged(it) } ?: CheckStatus.NotSeen
    CheckLineState.UNKNOWN, CheckLineState.OFF -> CheckStatus.NotSeen
}

@Composable
fun netName(type: ChartNetworkType): String = stringResource(
    when (type) {
        ChartNetworkType.FiveG -> R.string.status_net_5g
        ChartNetworkType.FourG -> R.string.status_net_4g
        ChartNetworkType.ThreeG -> R.string.status_net_3g
        ChartNetworkType.TwoG -> R.string.status_net_2g
    },
)

fun clockTime(context: Context, atMs: Long, zone: ZoneId): String {
    val format = DateFormat.getTimeFormat(context)
    format.timeZone = TimeZone.getTimeZone(zone)
    return format.format(Date(atMs))
}

/** The hero word state of a screen state, or null when the hero is the no-SIM card. */
fun heroState(state: StatusUiState): HeroState? = when (state) {
    StatusUiState.Loading -> HeroState.Starting
    is StatusUiState.Unavailable -> HeroState.UnknownVerdict
    is StatusUiState.Attack -> HeroState.LikelyAttack
    is StatusUiState.Watch -> HeroState.WorthALook
    is StatusUiState.Clear -> when (state.body.sentence) {
        HeroSentence.Starting -> HeroState.Starting
        is HeroSentence.Blind -> HeroState.Blind
        is HeroSentence.Partial -> HeroState.Partial
        HeroSentence.NoSim -> null
        is HeroSentence.Flagged, is HeroSentence.Quiet, is HeroSentence.AndroidOnly -> HeroState.AllClear
    }
}

/** Where the hero action goes, or null when it has no action. */
fun heroAction(state: StatusUiState): Route? {
    val body = (state as? WithBody)?.body ?: return null
    return when (val sentence = body.sentence) {
        is HeroSentence.Flagged -> body.leadIncident?.let { Route.Incident(it.value) }
        is HeroSentence.Blind -> fixRoute(sentence.cause)
        else -> null
    }
}

private fun fixRoute(cause: BlindCause?): Route =
    if (cause?.action == ProblemAction.GRANT_ROOT) Route.DeviceCheck else Route.Monitoring

@Composable
fun heroSentenceText(state: StatusUiState, zone: ZoneId): String {
    val body = (state as? WithBody)?.body
    return when {
        body != null -> heroSentence(body.sentence, zone)
        state is StatusUiState.Unavailable -> stringResource(R.string.status_hero_unavailable)
        else -> stringResource(R.string.status_hero_loading)
    }
}

@Composable
fun heroSentence(sentence: HeroSentence, zone: ZoneId): String {
    val context = LocalContext.current
    return when (sentence) {
        is HeroSentence.Flagged -> {
            val parts = buildList {
                sentence.sim?.let { add(stringResource(R.string.status_hero_sim, it)) }
                sentence.reasons.forEach { add(reasonText(it, zone)) }
                if (sentence.protected) add(stringResource(R.string.status_hero_protected))
            }
            parts.joinToString(JOIN)
        }
        is HeroSentence.Quiet -> {
            val at = clockTime(context, sentence.checkedMs, zone)
            when {
                sentence.simCount == 0 -> stringResource(R.string.status_hero_no_incident, at)
                sentence.allEncrypted == null -> stringResource(R.string.status_hero_no_incident, at)
                sentence.allEncrypted == false -> stringResource(R.string.status_hero_not_encrypted, at)
                else -> pluralStringResource(R.plurals.status_hero_encrypted, sentence.simCount, sentence.simCount, at)
            }
        }
        is HeroSentence.AndroidOnly ->
            stringResource(R.string.status_hero_android_only, clockTime(context, sentence.checkedMs, zone))
        HeroSentence.Starting -> stringResource(R.string.status_hero_starting)
        is HeroSentence.Blind -> causeText(sentence.cause, zone) ?: stringResource(R.string.status_cause_unknown)
        is HeroSentence.Partial -> causeText(sentence.cause, zone) ?: stringResource(R.string.status_hero_partial)
        HeroSentence.NoSim -> stringResource(R.string.status_hero_no_sim)
    }
}

@Composable
private fun reasonText(reason: HeroReason, zone: ZoneId): String {
    val time = reason.atMs?.let { clockTime(LocalContext.current, it, zone) }
    return when (reason.kind) {
        CheckKind.ENCRYPTION -> withTime(stringResource(R.string.status_reason_encryption), time)
        CheckKind.NETWORK_TYPE -> withTime(
            reason.to?.let { stringResource(R.string.status_reason_network_to, netName(it)) }
                ?: stringResource(R.string.status_reason_network),
            time,
        )
        CheckKind.IDENTITY_REQUESTS -> time?.let { stringResource(R.string.status_reason_identity_since, it) }
            ?: stringResource(R.string.status_reason_identity)
        CheckKind.LOCATION_REQUESTS,
        CheckKind.CELL_IDENTITY,
        CheckKind.SERVICE,
        CheckKind.SIM,
        CheckKind.CALL_FORWARDING,
        CheckKind.MODEM,
        -> withTime(stringResource(R.string.status_reason_family, stringResource(checkTitle(reason.kind))), time)
    }
}

private fun withTime(text: String, time: String?): String = if (time == null) text else "$text $time"

@Composable
fun causeText(cause: BlindCause?, zone: ZoneId): String? {
    if (cause == null) return null
    val since = cause.sinceMs?.let { clockTime(LocalContext.current, it, zone) }
    return when (cause.kind) {
        BlindCauseKind.ROOT_NOT_GRANTED -> stringResource(R.string.status_cause_root)
        BlindCauseKind.LINK_DOWN -> since?.let { stringResource(R.string.status_cause_link_down, it) }
            ?: stringResource(R.string.status_cause_unknown)
        BlindCauseKind.STOPPED -> since?.let { stringResource(R.string.status_cause_stopped, it) }
            ?: stringResource(R.string.status_cause_unknown)
        BlindCauseKind.FAILED_TO_START -> stringResource(R.string.status_cause_failed_start)
        BlindCauseKind.NO_DATA -> since?.let { stringResource(R.string.status_cause_no_data, it) }
            ?: stringResource(R.string.status_cause_unknown)
        BlindCauseKind.PARTLY_FAILING -> stringResource(R.string.status_cause_partly)
        BlindCauseKind.UNKNOWN -> stringResource(R.string.status_cause_unknown)
    }
}

@StringRes
fun checkTitle(kind: CheckKind): Int = when (kind) {
    CheckKind.ENCRYPTION -> R.string.status_check_encryption
    CheckKind.NETWORK_TYPE -> R.string.status_check_network
    CheckKind.IDENTITY_REQUESTS -> R.string.status_check_identity
    CheckKind.LOCATION_REQUESTS -> R.string.status_check_location
    CheckKind.CELL_IDENTITY -> R.string.status_check_cell
    CheckKind.SERVICE -> R.string.status_check_service
    CheckKind.SIM -> R.string.status_check_sim
    CheckKind.CALL_FORWARDING -> R.string.status_check_call_forwarding
    CheckKind.MODEM -> R.string.status_check_modem
}

/** The meta words of a SIM row: the cell and its trust. A cell or trust that is not known has no word. */
@Composable
fun simMeta(cell: CellLabel?, trust: TowerTrust?): List<String> = listOfNotNull(
    cell?.let { label ->
        when {
            label.id != null -> stringResource(R.string.status_sim_cell, label.id.toString())
            label.pci != null -> stringResource(R.string.status_sim_pci, label.pci)
            else -> null
        }
    },
    trust?.let { value ->
        when (value) {
            TowerTrust.TRUSTED -> stringResource(R.string.status_trust_known)
            TowerTrust.NEW -> stringResource(R.string.status_trust_new)
            TowerTrust.UNTRUSTED -> stringResource(R.string.status_trust_untrusted)
            TowerTrust.UNKNOWN -> null
        }
    },
)

/** The sub line of the Guard row. */
@Composable
fun guardSub(guard: GuardLine): String {
    if (guard.needsRoot) return stringResource(R.string.status_guard_needs_root)
    val parts = buildList {
        guard.facts.forEach { add(factText(it)) }
        if (guard.applied > 0) add(pluralStringResource(R.plurals.status_guard_applied, guard.applied, guard.applied))
        if (guard.held > 0) add(stringResource(R.string.status_guard_held, guard.held))
        if (guard.failed > 0) add(stringResource(R.string.status_guard_failed, guard.failed))
    }
    return if (parts.isEmpty()) stringResource(R.string.status_guard_nothing) else parts.joinToString(JOIN)
}

@Composable
private fun factText(fact: GuardFact): String {
    val base = stringResource(
        when (fact.kind) {
            GuardFactKind.NETWORK_2G_OFF -> R.string.status_guard_2g_off
            GuardFactKind.NETWORK_3G_OFF -> R.string.status_guard_3g_off
            GuardFactKind.REQUIRE_ENCRYPTION -> R.string.status_guard_require_encryption
            GuardFactKind.WIFI_CALLING_OFF -> R.string.status_guard_wifi_calling_off
        },
    )
    if (fact.sims.isEmpty()) return base
    val sims = stringResource(R.string.status_guard_sims, fact.sims.joinToString(", "))
    return stringResource(R.string.status_guard_fact_on_sims, base, sims)
}

/** The facts line under the week chart. A zero count is not shown. */
@Composable
fun weekFactsText(facts: WeekFacts): String {
    val incidents = if (facts.incidents > 0) {
        pluralStringResource(R.plurals.status_week_incidents, facts.incidents, facts.incidents)
    } else {
        stringResource(R.string.status_week_no_incidents)
    }
    val minutes = (facts.twoGMs / MINUTE_MS).toInt()
    val twoG = if (facts.twoGMs > 0L) stringResource(R.string.status_week_two_g, maxOf(1, minutes)) else null
    val cells = if (facts.cells > 0) {
        pluralStringResource(R.plurals.status_week_cells, facts.cells, facts.cells)
    } else {
        null
    }
    return listOfNotNull(incidents, twoG, cells).joinToString(JOIN)
}

private const val JOIN = " · "
private const val MINUTE_MS = 60_000L
