package dev.nightjar.mast.ui.status.check.ui

import android.annotation.SuppressLint
import android.content.Context
import androidx.annotation.StringRes
import dev.nightjar.mast.core.api.feature.StringRef
import dev.nightjar.mast.core.api.model.detection.IncidentType
import dev.nightjar.mast.core.api.read.CheckKind
import dev.nightjar.mast.core.api.read.DetectorSource
import dev.nightjar.mast.core.api.read.UnavailableReason
import dev.nightjar.mast.ui.status.R
import dev.nightjar.mast.ui.status.check.vm.RelatedState

/** The icon of a check family. */
fun checkIcon(kind: CheckKind): String = when (kind) {
    CheckKind.ENCRYPTION -> "lock"
    CheckKind.NETWORK_TYPE -> "signal_cellular_alt"
    CheckKind.IDENTITY_REQUESTS -> "badge"
    CheckKind.LOCATION_REQUESTS -> "location_on"
    CheckKind.CELL_IDENTITY -> "cell_tower"
    CheckKind.SERVICE -> "network_check"
    CheckKind.SIM -> "sim_card"
    CheckKind.CALL_FORWARDING -> "phone_forwarded"
    CheckKind.MODEM -> "memory"
}

/** The two lines "What it monitors" for a check family. The second line is null when one line says it all. */
@StringRes
fun watchesFirst(kind: CheckKind): Int = when (kind) {
    CheckKind.ENCRYPTION -> R.string.check_watch_encryption_1
    CheckKind.NETWORK_TYPE -> R.string.check_watch_network_1
    CheckKind.IDENTITY_REQUESTS -> R.string.check_watch_identity_1
    CheckKind.LOCATION_REQUESTS -> R.string.check_watch_location_1
    CheckKind.CELL_IDENTITY -> R.string.check_watch_cell_1
    CheckKind.SERVICE -> R.string.check_watch_service_1
    CheckKind.SIM -> R.string.check_watch_sim_1
    CheckKind.CALL_FORWARDING -> R.string.check_watch_forwarding_1
    CheckKind.MODEM -> R.string.check_watch_modem_1
}

@StringRes
fun watchesSecond(kind: CheckKind): Int? = when (kind) {
    CheckKind.ENCRYPTION -> R.string.check_watch_encryption_2
    CheckKind.NETWORK_TYPE -> R.string.check_watch_network_2
    CheckKind.IDENTITY_REQUESTS -> R.string.check_watch_identity_2
    CheckKind.LOCATION_REQUESTS -> R.string.check_watch_location_2
    CheckKind.CELL_IDENTITY -> R.string.check_watch_cell_2
    CheckKind.SERVICE -> R.string.check_watch_service_2
    CheckKind.SIM -> R.string.check_watch_sim_2
    CheckKind.CALL_FORWARDING -> R.string.check_watch_forwarding_2
    CheckKind.MODEM -> null
}

@StringRes
fun sourceWord(source: DetectorSource): Int = when (source) {
    DetectorSource.MODEM_LOGS -> R.string.check_source_modem_logs
    DetectorSource.ANDROID_RADIO -> R.string.check_source_android_radio
    DetectorSource.SECURITY_EVENTS -> R.string.check_source_security_events
    DetectorSource.FRAMEWORK -> R.string.check_source_framework
}

@StringRes
fun reasonWord(reason: UnavailableReason): Int = when (reason) {
    UnavailableReason.NEEDS_PLAINTEXT_MODEM_LOGS -> R.string.check_reason_plaintext_logs
    UnavailableReason.NEEDS_LSPOSED -> R.string.check_reason_lsposed
    UnavailableReason.NEEDS_BOOT_MODULE -> R.string.check_reason_boot_module
    UnavailableReason.NOT_ON_THIS_PHONE -> R.string.check_reason_not_on_phone
}

@StringRes
fun incidentTitle(type: IncidentType): Int = when (type) {
    IncidentType.FORCED_2G -> R.string.check_type_forced_2g
    IncidentType.ENCRYPTION_OFF -> R.string.check_type_encryption_off
    IncidentType.SIM_ID_REQUESTED -> R.string.check_type_sim_id
    IncidentType.UNTRUSTED_TOWER -> R.string.check_type_untrusted_cell
    IncidentType.LOCKED_OUT -> R.string.check_type_locked_out
    IncidentType.LOCATION_REQUESTED -> R.string.check_type_location
    IncidentType.SIM_COMMAND -> R.string.check_type_sim_command
    IncidentType.FORWARDING_CHANGED -> R.string.check_type_forwarding
    IncidentType.MODEM_CRASHED -> R.string.check_type_modem_restarted
    IncidentType.SERVICE_DROPPED -> R.string.check_type_service_dropped
    IncidentType.DEVICE_INTEGRITY -> R.string.check_type_integrity
    IncidentType.INFO_ONLY -> R.string.check_type_info
}

@StringRes
fun relatedWord(state: RelatedState): Int = when (state) {
    RelatedState.ON -> R.string.check_related_on
    RelatedState.HELD -> R.string.check_related_held
    RelatedState.FAILED -> R.string.check_related_failed
    RelatedState.PAUSED -> R.string.check_related_paused
}

/**
 * Resolves a descriptor reference (`@string/<key>`) in the app resources. Null when the app has no such
 * string.
 */
@SuppressLint("DiscouragedApi")
fun Context.resolveRef(ref: StringRef?): String? {
    if (ref == null) return null
    return resolveKey(ref.key)
}

/**
 * The title of a detector: the detector title string of its descriptor (`strings.title`, which is
 * `<analyzer id>_title` for every detector of a check family; dashes become underscores). When the app has
 * no such string, the row reads "Detector": it never shows an ID.
 */
fun Context.detectorTitle(id: String): String =
    resolveKey(id.replace('-', '_').lowercase() + "_title") ?: getString(R.string.check_detector_untitled)

/** The title of a related protection, from its descriptor. Never an ID: "Protection" when the app has no string. */
fun Context.relatedTitle(ref: StringRef?): String = resolveRef(ref) ?: getString(R.string.check_related_untitled)

@SuppressLint("DiscouragedApi")
private fun Context.resolveKey(key: String): String? {
    val id = resources.getIdentifier(key, "string", packageName)
    return if (id == 0) null else runCatching { getString(id) }.getOrNull()
}
