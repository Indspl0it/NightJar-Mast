package dev.nightjar.mast.ui.protect.home.ui

import dev.nightjar.mast.ui.protect.state.hold.ShieldHold
import android.annotation.SuppressLint
import android.content.Context
import android.provider.Settings
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import dev.nightjar.mast.core.api.feature.StringRef
import dev.nightjar.mast.core.api.model.policy.Level
import dev.nightjar.mast.core.api.read.AppliedState
import dev.nightjar.mast.core.api.read.HeldReason
import dev.nightjar.mast.core.api.read.WifiCallingMode
import dev.nightjar.mast.dal.api.plugin.SimSlot
import dev.nightjar.mast.ui.design.component.kit.NjRowStatus
import dev.nightjar.mast.ui.protect.home.vm.AppliedItem
import dev.nightjar.mast.ui.protect.home.vm.ShieldCategoryKey
import dev.nightjar.mast.ui.protect.home.vm.ShieldValue
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale
import dev.nightjar.mast.ui.design.component.protect.ProtectLevel
import dev.nightjar.mast.ui.design.component.protect.RadioTouch
import dev.nightjar.mast.ui.design.component.protect.ShieldDescriptor
import dev.nightjar.mast.ui.design.component.protect.ShieldState
import dev.nightjar.mast.ui.protect.R
import dev.nightjar.mast.ui.protect.home.vm.ShieldAvailability
import dev.nightjar.mast.ui.protect.home.vm.ShieldItem
import dev.nightjar.mast.ui.protect.home.vm.ShieldKey

/** The title string of a built-in shield. */
fun ShieldKey.titleRes(): Int = when (this) {
    ShieldKey.BLOCK_2G -> R.string.protect_shield_block_2g
    ShieldKey.REQUIRE_ENCRYPTION -> R.string.protect_shield_require_encryption
    ShieldKey.HIDE_SIM_ID -> R.string.protect_shield_hide_sim_id
    ShieldKey.SILENT_SMS_ALERTS -> R.string.protect_shield_silent_sms
    ShieldKey.CALL_FORWARDING_WATCH -> R.string.protect_shield_call_forwarding
    ShieldKey.LOCK_DOWN_ON_ATTACK -> R.string.protect_shield_lockdown_on_attack
}

/** The one-line meaning of a built-in shield. */
fun ShieldKey.lineRes(): Int = when (this) {
    ShieldKey.BLOCK_2G -> R.string.protect_shield_block_2g_line
    ShieldKey.REQUIRE_ENCRYPTION -> R.string.protect_shield_require_encryption_line
    ShieldKey.HIDE_SIM_ID -> R.string.protect_shield_hide_sim_id_line
    ShieldKey.SILENT_SMS_ALERTS -> R.string.protect_shield_silent_sms_line
    ShieldKey.CALL_FORWARDING_WATCH -> R.string.protect_shield_call_forwarding_line
    ShieldKey.LOCK_DOWN_ON_ATTACK -> R.string.protect_shield_lockdown_on_attack_line
}

/** The parts of the radio that a built-in shield changes. Alert-only shields change nothing. */
fun ShieldKey.touches(): Set<RadioTouch> = when (this) {
    ShieldKey.BLOCK_2G, ShieldKey.REQUIRE_ENCRYPTION, ShieldKey.LOCK_DOWN_ON_ATTACK -> setOf(RadioTouch.NetworkType)
    ShieldKey.HIDE_SIM_ID -> setOf(RadioTouch.Identity)
    ShieldKey.SILENT_SMS_ALERTS, ShieldKey.CALL_FORWARDING_WATCH -> emptySet()
}

/**
 * Resolves a descriptor string reference (`@string/<key>`) in the app resources. Returns null when
 * the app has no such string, so that the caller can fall back to its own text.
 */
@SuppressLint("DiscouragedApi")
fun Context.resolve(ref: StringRef?): String? {
    if (ref == null) return null
    val id = resources.getIdentifier(ref.key, "string", packageName)
    return if (id == 0) null else runCatching { getString(id) }.getOrNull()
}

/** The design descriptor of a shield row. A shield with no title shows its feature ID. */
@Composable
fun shieldDescriptor(item: ShieldItem): ShieldDescriptor {
    val context = LocalContext.current
    val title = context.resolve(item.title) ?: item.key?.let { stringResource(it.titleRes()) } ?: item.featureId
    val line = context.resolve(item.summary) ?: item.key?.let { stringResource(it.lineRes()) }.orEmpty()
    return ShieldDescriptor(
        icon = item.icon,
        title = title,
        line = line,
        touches = item.key?.touches() ?: setOf(RadioTouch.NetworkType),
    )
}

/** The design switch state of a shield row. */
@Composable
fun shieldState(item: ShieldItem): ShieldState = when (item.availability) {
    // The user turned it on and it is not applied now: say why, so the switch is never silently stuck.
    ShieldAvailability.AVAILABLE ->
        item.hold?.let { ShieldState.Inactive(stringResource(it.textRes())) } ?: ShieldState.Available(item.on)
    ShieldAvailability.NOT_AVAILABLE_YET ->
        ShieldState.Inactive(stringResource(R.string.protect_shield_not_available_yet))
    ShieldAvailability.NOT_ON_THIS_PHONE -> ShieldState.Inactive(stringResource(R.string.protect_shield_not_on_phone))
    ShieldAvailability.NEEDS_LSPOSED -> ShieldState.Inactive(stringResource(R.string.state_lsposed_needs))
}

/** The design level. */
fun Level.toDesign(): ProtectLevel = when (this) {
    Level.WATCH -> ProtectLevel.Watch
    Level.GUARD -> ProtectLevel.Guard
    Level.LOCKDOWN -> ProtectLevel.Lockdown
}

/** The core level. */
fun ProtectLevel.toCore(): Level = when (this) {
    ProtectLevel.Watch -> Level.WATCH
    ProtectLevel.Guard -> Level.GUARD
    ProtectLevel.Lockdown -> Level.LOCKDOWN
}

/** True when the system animator scale is 0 (the "remove animations" setting). */
@Composable
fun rememberReducedMotion(): Boolean {
    val context = LocalContext.current
    return remember(context) { reducedMotion(context) }
}

private fun reducedMotion(context: Context): Boolean = runCatching {
    Settings.Global.getFloat(context.contentResolver, Settings.Global.ANIMATOR_DURATION_SCALE, 1f) == 0f
}.getOrDefault(false)

/** The calm line of a shield that is on but not applied now. */
fun ShieldHold.textRes(): Int = when (this) {
    ShieldHold.WAITING_FOR_HOOK -> R.string.protect_hold_waiting_for_hook
    ShieldHold.NOT_READY -> R.string.protect_hold_not_ready
    ShieldHold.PAUSED_BY_GUARD -> R.string.protect_hold_paused_by_guard
    ShieldHold.UNSUPPORTED -> R.string.protect_hold_unsupported
}

/** The text of the group label of a shield category. */
fun ShieldCategoryKey.labelRes(): Int = when (this) {
    ShieldCategoryKey.NETWORK -> R.string.protect_cat_network
    ShieldCategoryKey.LOCATION -> R.string.protect_cat_location
    ShieldCategoryKey.CALLS_SIM -> R.string.protect_cat_calls_sim
    ShieldCategoryKey.TELEMETRY -> R.string.protect_cat_telemetry
}

/** The text at the end of a shield row. */
fun ShieldValue.labelRes(): Int = when (this) {
    ShieldValue.LEVEL_DEFAULT -> R.string.protect_value_default
    ShieldValue.ON -> R.string.protect_value_on
    ShieldValue.OFF -> R.string.protect_value_off
    ShieldValue.NEEDS_LSPOSED -> R.string.state_lsposed_needs
    ShieldValue.NOT_ON_PHONE -> R.string.protect_shield_not_on_phone
    ShieldValue.NOT_AVAILABLE -> R.string.protect_value_not_visible
}

/** The text of a Wi-Fi calling mode in the rules group. */
fun WifiCallingMode.labelRes(): Int = when (this) {
    WifiCallingMode.FOLLOW_LEVEL -> R.string.protect_wifi_follow
    WifiCallingMode.FAMILIAR_ONLY -> R.string.protect_wifi_familiar_only
    WifiCallingMode.EVERY_NETWORK -> R.string.protect_wifi_every
    WifiCallingMode.OFF -> R.string.protect_wifi_off
}

/** The button of a row of "Applied now". */
enum class AppliedAction { NONE, RESTART, RESUME }

/** The words of one row of "Applied now". */
data class AppliedRowText(
    val title: String,
    val status: NjRowStatus,
    val detail: String?,
    val readBack: String?,
    val reason: String?,
    val action: AppliedAction,
)

/**
 * The words of one row of "Applied now".
 *
 * - A held change names what it waits for under the title. A change that needs a modem restart gets
 *   the Restart button; while the restart runs, the row says so and has no button.
 * - A paused change gets the Resume button.
 * - A failed change says that the write failed, with the cause of its journal reason key when the
 *   key is known. NightJar does not retry it.
 */
fun appliedRowText(item: AppliedItem, restarting: Boolean, zone: ZoneId, context: Context): AppliedRowText {
    val title = context.resolve(item.title)
        ?: item.key?.let { context.getString(it.titleRes()) }
        ?: item.featureId
    val scope = item.sim?.let { simName(context, it) } ?: context.getString(R.string.protect_all_sims)
    val status = when (item.state) {
        AppliedState.APPLIED -> NjRowStatus.Applied
        AppliedState.HELD -> NjRowStatus.Held
        AppliedState.FAILED -> NjRowStatus.Failed
        AppliedState.PAUSED -> NjRowStatus.Paused
    }
    val readBack = item.readbackMs
        ?.takeIf { item.state == AppliedState.APPLIED }
        ?.let { context.getString(R.string.protect_read_back, clockText(it, zone)) }
    var action = AppliedAction.NONE
    var reason: String? = null
    var extra: String? = null
    when (item.state) {
        AppliedState.HELD -> when (item.heldReason) {
            HeldReason.CALL_ACTIVE -> extra = context.getString(R.string.protect_held_call)
            HeldReason.WAITING_FOR_HOOK -> extra = context.getString(R.string.protect_held_hook)
            HeldReason.NEEDS_MODEM_RESTART -> if (restarting) {
                extra = context.getString(R.string.protect_restarting)
            } else {
                action = AppliedAction.RESTART
                reason = context.getString(R.string.protect_held_restart)
            }
            null -> Unit
        }
        AppliedState.PAUSED -> {
            action = AppliedAction.RESUME
            reason = context.getString(R.string.protect_paused_reason)
        }
        AppliedState.FAILED -> extra = failureText(context, item.failureReason)
        AppliedState.APPLIED -> Unit
    }
    return AppliedRowText(
        title = title,
        status = status,
        detail = listOfNotNull(scope, extra).joinToString(" · "),
        readBack = readBack,
        reason = reason,
        action = action,
    )
}

/** "SIM 1" for the slot [slot]. Slots count from zero; the name counts from one. */
fun simName(context: Context, slot: SimSlot): String =
    context.getString(R.string.protect_sim_label, slot.index + 1)

/** The 24-hour time of [epochMs] in [zone], for example "14:02". */
fun clockText(epochMs: Long, zone: ZoneId): String =
    CLOCK_FORMAT.format(Instant.ofEpochMilli(epochMs).atZone(zone))

/** The short day and 24-hour time of [epochMs] in [zone], for example "Mon 09:08". */
fun dayClockText(epochMs: Long, zone: ZoneId, locale: Locale): String =
    DateTimeFormatter.ofPattern("EEE HH:mm", locale).format(Instant.ofEpochMilli(epochMs).atZone(zone))

private val CLOCK_FORMAT: DateTimeFormatter = DateTimeFormatter.ofPattern("HH:mm", Locale.ROOT)
