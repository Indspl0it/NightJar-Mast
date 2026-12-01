package dev.nightjar.mast.ui.health.ui

import dev.nightjar.mast.ui.health.vm.CapabilitySourceKind
import android.content.Context
import androidx.annotation.StringRes
import androidx.compose.runtime.Composable
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import dev.nightjar.mast.core.api.read.MonitoringPart
import dev.nightjar.mast.core.api.read.ProblemAction
import dev.nightjar.mast.core.api.read.ProblemCause
import dev.nightjar.mast.core.api.read.SourceState
import dev.nightjar.mast.core.api.service.control.RestartOutcome
import dev.nightjar.mast.ui.health.R
import dev.nightjar.mast.ui.health.state.lsposed.LsposedRowState
import dev.nightjar.mast.ui.health.vm.HealthHeadline
import java.math.RoundingMode
import java.text.NumberFormat
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

/** The header word of the Monitoring screen for a headline. */
@StringRes
fun HealthHeadline.wordRes(): Int = when (this) {
    HealthHeadline.HEALTHY -> R.string.monitoring_word_live
    HealthHeadline.DEGRADED -> R.string.monitoring_word_limited
    HealthHeadline.NOT_WATCHING -> R.string.monitoring_word_not_watching
    HealthHeadline.STARTING -> R.string.monitoring_word_starting
    HealthHeadline.UNKNOWN -> R.string.monitoring_word_not_known
    HealthHeadline.NOT_AVAILABLE -> R.string.monitoring_word_not_available
}

/** The title of a part, in a problem row, a source row and the access list. */
@StringRes
fun MonitoringPart.titleRes(): Int = when (this) {
    MonitoringPart.ROOT -> R.string.part_root
    MonitoringPart.BRIDGE -> R.string.part_bridge
    MonitoringPart.MODEM_LINK -> R.string.part_modem_link
    MonitoringPart.MODEM_LOGS -> R.string.part_modem_logs
    MonitoringPart.CORRELATOR -> R.string.part_correlator
    MonitoringPart.STORE -> R.string.part_store
    MonitoringPart.BOOT_MODULE -> R.string.part_boot_module
    MonitoringPart.HOOK -> R.string.part_hook
    MonitoringPart.CHECKS -> R.string.part_checks
    MonitoringPart.PROTECTION -> R.string.part_protection
    MonitoringPart.SERVICE -> R.string.part_service
}

/**
 * What a part does, for its source row. The modem logs say that their message contents are
 * encrypted only when [logsEncrypted] is true, so the row never states a limit that does not hold.
 */
@StringRes
fun MonitoringPart.subRes(logsEncrypted: Boolean): Int = when (this) {
    MonitoringPart.BRIDGE -> R.string.part_sub_bridge
    MonitoringPart.MODEM_LINK -> R.string.part_sub_modem_link
    MonitoringPart.MODEM_LOGS ->
        if (logsEncrypted) R.string.part_sub_modem_logs_encrypted else R.string.part_sub_modem_logs
    MonitoringPart.CORRELATOR -> R.string.part_sub_correlator
    MonitoringPart.STORE -> R.string.part_sub_store
    MonitoringPart.CHECKS -> R.string.part_sub_checks
    MonitoringPart.PROTECTION -> R.string.part_sub_protection
    MonitoringPart.SERVICE -> R.string.part_sub_service
    // These parts have no source row. They read as not available if one ever asks.
    MonitoringPart.ROOT, MonitoringPart.BOOT_MODULE, MonitoringPart.HOOK -> R.string.part_sub_not_available
}

/** The glyph of a part in a source row. */
fun MonitoringPart.icon(): String = when (this) {
    MonitoringPart.ROOT -> "lock"
    MonitoringPart.BRIDGE -> "terminal"
    MonitoringPart.MODEM_LINK -> "signal_cellular_alt"
    MonitoringPart.MODEM_LOGS -> "memory"
    MonitoringPart.CORRELATOR -> "timeline"
    MonitoringPart.STORE -> "database"
    MonitoringPart.BOOT_MODULE -> "install_mobile"
    MonitoringPart.HOOK -> "extension"
    MonitoringPart.CHECKS -> "task_alt"
    MonitoringPart.PROTECTION -> "shield"
    MonitoringPart.SERVICE -> "monitor_heart"
}

/** What a part does not do while it has a problem. */
@StringRes
fun MonitoringPart.effectRes(): Int = when (this) {
    MonitoringPart.ROOT -> R.string.problem_effect_root
    MonitoringPart.BRIDGE -> R.string.problem_effect_bridge
    MonitoringPart.MODEM_LINK -> R.string.problem_effect_modem_link
    MonitoringPart.MODEM_LOGS -> R.string.problem_effect_modem_logs
    MonitoringPart.CORRELATOR -> R.string.problem_effect_correlator
    MonitoringPart.STORE -> R.string.problem_effect_store
    MonitoringPart.BOOT_MODULE -> R.string.problem_effect_boot_module
    MonitoringPart.HOOK -> R.string.problem_effect_hook
    MonitoringPart.CHECKS -> R.string.problem_effect_checks
    MonitoringPart.PROTECTION -> R.string.problem_effect_protection
    MonitoringPart.SERVICE -> R.string.problem_effect_service
}

/** The cause line of a problem. It takes the time that the problem began as its one argument. */
@StringRes
fun ProblemCause.causeRes(): Int = when (this) {
    ProblemCause.NOT_GRANTED -> R.string.problem_cause_not_granted
    ProblemCause.STOPPED -> R.string.problem_cause_stopped
    ProblemCause.FAILED_TO_START -> R.string.problem_cause_failed_to_start
    ProblemCause.LINK_DOWN -> R.string.problem_cause_link_down
    ProblemCause.NO_DATA -> R.string.problem_cause_no_data
    ProblemCause.PARTLY_FAILING -> R.string.problem_cause_partly_failing
}

/** The button label of a problem action, or null when the problem has no action. */
@StringRes
fun ProblemAction.labelRes(): Int? = when (this) {
    ProblemAction.GRANT_ROOT -> R.string.problem_action_grant_root
    ProblemAction.RESTART_MONITORING -> R.string.problem_action_restart
    ProblemAction.RESTART_MODEM -> R.string.problem_action_restart_modem
    ProblemAction.INSTALL_BOOT_MODULE -> R.string.problem_action_install_boot_module
    ProblemAction.INSTALL_HOOK -> R.string.problem_action_install_guide
    ProblemAction.NONE -> null
}

/** The glyph of a problem action. */
fun ProblemAction.icon(): String? = when (this) {
    ProblemAction.GRANT_ROOT -> "lock_open"
    ProblemAction.RESTART_MONITORING, ProblemAction.RESTART_MODEM -> "restart_alt"
    ProblemAction.INSTALL_BOOT_MODULE -> "install_mobile"
    ProblemAction.INSTALL_HOOK -> "menu_book"
    ProblemAction.NONE -> null
}

/** The state word at the end of a source row. */
@StringRes
fun SourceState.sourceWordRes(): Int = when (this) {
    SourceState.LIVE -> R.string.source_state_live
    SourceState.DEGRADED -> R.string.source_state_partly
    SourceState.OFF -> R.string.source_state_off
    SourceState.NOT_AVAILABLE, SourceState.UNKNOWN -> R.string.source_state_not_known
}

/** The word for the LSPosed state. A null state is not known. */
@StringRes
fun LsposedRowState?.wordRes(): Int = when (this) {
    LsposedRowState.ACTIVE -> R.string.access_lsposed_active
    LsposedRowState.STARTING -> R.string.access_lsposed_starting
    LsposedRowState.DEGRADED -> R.string.access_lsposed_partly
    LsposedRowState.NOT_ACTIVE -> R.string.access_lsposed_not_active
    null -> R.string.access_not_known
}

/** The sentence for the end of a modem restart. */
@StringRes
fun RestartOutcome.noteRes(): Int = when (this) {
    RestartOutcome.DONE -> R.string.restart_outcome_done
    RestartOutcome.ALREADY_RUNNING -> R.string.restart_outcome_already_running
    RestartOutcome.NO_ROOT -> R.string.restart_outcome_no_root
    RestartOutcome.NOT_FOUND -> R.string.restart_outcome_not_found
    RestartOutcome.FAILED -> R.string.restart_outcome_failed
    RestartOutcome.CALL_ACTIVE -> R.string.restart_outcome_call_active
}

/**
 * The text of each refused request. A known code gets its own sentence. All unknown codes give one
 * general sentence, so the screen never shows a raw code. Each text appears once.
 */
internal fun modemRefusalTextRes(codes: List<String>): List<Int> = codes.map { code ->
    when (code) {
        "nas_subscription_bind" -> R.string.health_modem_refuses_reject_events
        "mdlog_ram_mount_refused" -> R.string.health_modem_refuses_log_memory
        "mdlog_folder_unsafe" -> R.string.health_modem_refuses_log_folder
        "mdlog_hole_punch_unsupported" -> R.string.health_modem_refuses_log_space
        "chipset_modem_log" -> R.string.health_modem_refuses_chipset_log
        else -> R.string.health_modem_refuses_other
    }
}.distinct()

/**
 * The limit lines for the modem. The sentence about encrypted message contents appears only when
 * the device profile says that the logs are encrypted, so the screen never states a limit that does not hold.
 */
internal fun modemLimitTextRes(logsEncrypted: Boolean): List<Int> =
    if (logsEncrypted) listOf(R.string.health_modem_limit) else emptyList()

/** A time of day in 24-hour form, for example "13:40". */
fun clockText(ms: Long, zone: ZoneId, locale: Locale = Locale.getDefault()): String =
    DateTimeFormatter.ofPattern("HH:mm", locale).format(Instant.ofEpochMilli(ms).atZone(zone))

/** A short weekday and 24-hour time, for example "Fri 22:15". */
fun weekdayTime(ms: Long, zone: ZoneId = ZoneId.systemDefault(), locale: Locale = Locale.getDefault()): String =
    DateTimeFormatter.ofPattern("EEE HH:mm", locale).format(Instant.ofEpochMilli(ms).atZone(zone))

/** A short weekday name, for example "Fri". */
fun weekdayText(ms: Long, zone: ZoneId, locale: Locale = Locale.getDefault()): String =
    DateTimeFormatter.ofPattern("EEE", locale).format(Instant.ofEpochMilli(ms).atZone(zone))

/**
 * The time that something began: the time of day when it is the same day as [nowMs], else the weekday and
 * the time. It reads the days in [zone].
 */
fun sinceText(ms: Long, nowMs: Long, zone: ZoneId, locale: Locale = Locale.getDefault()): String {
    val day = Instant.ofEpochMilli(ms).atZone(zone).toLocalDate()
    val today = Instant.ofEpochMilli(nowMs).atZone(zone).toLocalDate()
    return if (day == today) clockText(ms, zone, locale) else weekdayTime(ms, zone, locale)
}

/** A percent with at most two decimals, never rounded up (the value is already rounded down). */
fun percentText(percent: Double, locale: Locale = Locale.getDefault()): String =
    NumberFormat.getPercentInstance(locale).apply {
        maximumFractionDigits = 2
        roundingMode = RoundingMode.DOWN
    }.format(percent / PERCENT_DIVISOR)

/** A battery percent with at most one decimal. */
fun batteryText(percent: Double, locale: Locale = Locale.getDefault()): String =
    NumberFormat.getPercentInstance(locale).apply { maximumFractionDigits = 1 }.format(percent / PERCENT_DIVISOR)

/** A short duration: "9 s", "14 min", "2 h 5 min" or "3 h". Less than a second reads "0 s". */
fun durationText(context: Context, ms: Long): String {
    val seconds = (ms.coerceAtLeast(0L) / SECOND_MS)
    return when {
        seconds < SECONDS_PER_MINUTE -> context.getString(R.string.duration_seconds, seconds.toInt())
        seconds < SECONDS_PER_HOUR -> context.getString(R.string.duration_minutes, (seconds / SECONDS_PER_MINUTE).toInt())
        else -> {
            val hours = (seconds / SECONDS_PER_HOUR).coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
            val minutes = ((seconds % SECONDS_PER_HOUR) / SECONDS_PER_MINUTE).toInt()
            if (minutes == 0) {
                context.getString(R.string.duration_hours_whole, hours)
            } else {
                context.getString(R.string.duration_hours, hours, minutes)
            }
        }
    }
}

/** The same as [durationText] with the context of the composition. */
@Composable
fun durationText(ms: Long): String = durationText(LocalContext.current, ms)

/** The cause line of a problem with the time that it began. */
@Composable
fun causeText(cause: ProblemCause, sinceMs: Long, nowMs: Long, zone: ZoneId): String =
    stringResource(cause.causeRes(), sinceText(sinceMs, nowMs, zone))

private const val SECOND_MS = 1_000L
private const val SECONDS_PER_MINUTE = 60L
private const val SECONDS_PER_HOUR = 3_600L
private const val PERCENT_DIVISOR = 100.0

fun CapabilitySourceKind.titleRes(): Int = when (this) {
    CapabilitySourceKind.ANDROID_RADIO -> R.string.source_android_radio
    CapabilitySourceKind.SECURITY_EVENTS -> R.string.source_security_events
}

fun CapabilitySourceKind.subRes(): Int = when (this) {
    CapabilitySourceKind.ANDROID_RADIO -> R.string.source_android_radio_sub
    CapabilitySourceKind.SECURITY_EVENTS -> R.string.source_security_events_sub
}

fun CapabilitySourceKind.icon(): String = when (this) {
    CapabilitySourceKind.ANDROID_RADIO -> "cell_tower"
    CapabilitySourceKind.SECURITY_EVENTS -> "lock"
}
