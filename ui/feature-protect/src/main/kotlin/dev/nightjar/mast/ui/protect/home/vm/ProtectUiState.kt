package dev.nightjar.mast.ui.protect.home.vm

import dev.nightjar.mast.core.api.feature.FeatureCategory
import dev.nightjar.mast.core.api.feature.FeatureDescriptor
import dev.nightjar.mast.core.api.feature.ShieldGroup
import dev.nightjar.mast.core.api.feature.StringRef
import dev.nightjar.mast.core.api.model.policy.Level
import dev.nightjar.mast.core.api.read.AllowedNow
import dev.nightjar.mast.core.api.read.AppliedState
import dev.nightjar.mast.core.api.read.HeldReason
import dev.nightjar.mast.core.api.read.ProtectionState
import dev.nightjar.mast.core.api.read.RadioGeneration
import dev.nightjar.mast.core.api.read.WifiCallingMode
import dev.nightjar.mast.dal.api.plugin.SimSlot
import dev.nightjar.mast.ui.protect.state.hold.ShieldHold
import dev.nightjar.mast.ui.protect.state.lockdown.LockdownEndStep
import dev.nightjar.mast.ui.protect.state.lockdown.LockdownUntil
import java.time.LocalDate

/** Why a shield cannot change now. */
enum class ShieldAvailability {
    /** The shield works on this phone. */
    AVAILABLE,

    /** No source reports the shield yet. */
    NOT_AVAILABLE_YET,

    /** This phone lacks the capability or install level the shield needs. */
    NOT_ON_THIS_PHONE,

    /** The shield needs the LSPosed plug-in, and the plug-in is not active. */
    NEEDS_LSPOSED,

    /**
     * The LSPosed plug-in is present, but the hooks in the system processes have not linked to the app. It stays
     * so while a system process that the shield needs is missing from the LSPosed scope of the app.
     */
    HOOK_NOT_LINKED,
}

/** A one-line notice on the Protect screen. The screen shows it once and then clears it. */
enum class ProtectNotice {
    /** The action has no enforcement path yet. Nothing changed. */
    ACTION_NOT_AVAILABLE_YET,

    /** The change could not be saved. Nothing changed. */
    CHANGE_FAILED,

    /** The modem restart did not run, because a call is active. The user can restart after the call. */
    RESTART_SKIPPED_CALL,

    /** The modem restart did not finish. */
    RESTART_FAILED,
}

/**
 * One shield row.
 *
 * @property featureId The feature descriptor ID.
 * @property key The built-in entry, when the row comes from the built-in list.
 * @property title The descriptor title, when a descriptor gives it.
 * @property summary The descriptor summary, when a descriptor gives it.
 * @property icon The Material Symbols name.
 * @property on The current switch value. Never true when [availability] is not available.
 * @property blockedThisWeek The number of blocks this week.
 * @property hold Why the shield is on but not applied now, or null. The change runs by itself when
 *   the cause clears.
 * @property category The group of the shield on the Protect screen.
 * @property value What the row shows at its end: the level default, the user's On or Off, or why the
 *   shield cannot work on this phone.
 */
data class ShieldItem(
    val featureId: String,
    val key: ShieldKey?,
    val title: StringRef?,
    val summary: StringRef?,
    val icon: String,
    val on: Boolean,
    val availability: ShieldAvailability,
    val blockedThisWeek: Int,
    val hold: ShieldHold? = null,
    val category: ShieldCategoryKey = ShieldCategoryKey.NETWORK,
    val value: ShieldValue = ShieldValue.LEVEL_DEFAULT,
)

/** The groups of the shield list on the Protect screen, in the order that the screen shows them. */
enum class ShieldCategoryKey {
    /** Network types, encryption, barring and cell choice. */
    NETWORK,

    /** Location data that the phone sends or answers. */
    LOCATION,

    /** Calls, Wi-Fi calling and the SIM. */
    CALLS_SIM,

    /** Telemetry and logs that leave the modem. */
    TELEMETRY,
}

/** What the end of a shield row says. */
enum class ShieldValue {
    /** No user choice. The protection level decides. */
    LEVEL_DEFAULT,

    /** The user turned the shield on. */
    ON,

    /** The user turned the shield off. */
    OFF,

    /** The shield needs the LSPosed module, and it is not active. */
    NEEDS_LSPOSED,

    /** This phone lacks the part that the shield needs. Neutral, not a fault. */
    NOT_ON_PHONE,

    /** No source reports the shield. Neutral, not a fault. */
    NOT_AVAILABLE,

    /** The LSPosed plug-in is present, but its hooks have not linked to the app. */
    HOOK_NOT_LINKED,
}

/** One row of "Applied now": a change that is live, held, failed or paused. */
data class AppliedItem(
    val featureId: String,
    val key: ShieldKey?,
    val title: StringRef?,
    val sim: SimSlot?,
    val state: AppliedState,
    val readbackMs: Long?,
    val heldReason: HeldReason?,
    val failureReason: String?,
)

/** The summaries of the rules group. A null value means the source is not bound or not readable. */
data class RulesSummary(
    val placesCount: Int? = null,
    val scheduleOn: Boolean? = null,
    val wifiCalling: WifiCallingMode? = null,
    val lockdownOnAttack: Boolean? = null,
    val airplaneOnAttack: Boolean? = null,
    val untrustedCount: Int? = null,
)

/** One day of the "This week" bars. A null count means no data for that day. */
data class BlockedDay(val day: LocalDate, val count: Int?)

/** The "This week" card. */
data class WeekBlocks(val today: LocalDate, val days: List<BlockedDay>, val total: Long)

/**
 * The state of the Protect screen.
 *
 * @property loading True until the first state arrives.
 * @property dataAvailable True when a protection state source is bound and sent a state.
 * @property level The effective protection level, or null when not known.
 * @property lockdownActive True when a lockdown is on for any slot.
 * @property lockdownUntil When the active lockdown ends, or null when none is active.
 * @property lockdownEnd The step of "End lockdown" on the lockdown chip.
 * @property canEndLockdown True when a policy engine can end the lockdown.
 * @property week The "This week" card, or null when no source gives it.
 * @property placesCount The number of place rules, or null when not known.
 * @property modemSettingsLocked The number of locked modem settings, or null when not known.
 * @property saving True while a level change is being written or waits to be written.
 * @property applyOutcome What the last pass of the saved level did to the radio, or null when no
 *   pass has reported or a save runs.
 * @property allowed The radio that each SIM allows now, or null when no read model is bound.
 * @property connected The radio generation that each SIM uses now, by SIM slot index. A SIM with no
 *   serving cell, stale live data or no live feed has no entry, and the matrix shows no dot for it.
 * @property applied The live changes, newest first.
 * @property rules The summaries of the rules group.
 * @property lastChangeMs When the newest change in the change log began, or null when the log is empty or
 *   not readable.
 * @property snapshot The stock snapshot that Restore everything puts back, or null when no source is bound
 *   or it has not answered. Null hides the row.
 * @property restarting True while a modem restart that the user started runs.
 * @property callActive True while a call is active. A change waits for the end of the call.
 * @property unreadable The sources that failed to read. Each block of a failed source says "not readable"
 *   in place of an empty or default value. It is neutral: no fault mark.
 */
data class ProtectUiState(
    val loading: Boolean = true,
    val dataAvailable: Boolean = false,
    val level: Level? = null,
    val lockdownActive: Boolean = false,
    val lockdownUntil: LockdownUntil? = null,
    val lockdownEnd: LockdownEndStep = LockdownEndStep.IDLE,
    val canEndLockdown: Boolean = false,
    val week: WeekBlocks? = null,
    val shields: List<ShieldItem> = emptyList(),
    val placesCount: Int? = null,
    val modemSettingsLocked: Int? = null,
    val notice: ProtectNotice? = null,
    val saving: Boolean = false,
    val applyOutcome: ApplyOutcome? = null,
    val allowed: AllowedNow? = null,
    val connected: Map<Int, RadioGeneration> = emptyMap(),
    /** True when the modem logs of this phone are encrypted: the allowed grid marks an unread encryption state with it. */
    val modemLogsEncrypted: Boolean = false,
    val applied: List<AppliedItem> = emptyList(),
    val rules: RulesSummary = RulesSummary(),
    val lastChangeMs: Long? = null,
    val snapshot: StockSnapshotView? = null,
    val restarting: Boolean = false,
    val callActive: Boolean = false,
    val unreadable: Set<ProtectReadPart> = emptySet(),
) {
    /** The shields that are on and available. */
    val shieldsOn: Int get() = shields.count { it.on && it.availability == ShieldAvailability.AVAILABLE }
}

/** The effective level for the whole phone: a lockdown wins, then the device policy, then the first SIM. */
fun effectiveLevel(state: ProtectionState): Level? {
    if (state.policies.any { it.lockdown != null }) return Level.LOCKDOWN
    val device = state.policies.firstOrNull { it.sim.isDevice }
    return (device ?: state.policies.minByOrNull { it.sim.index })?.level
}

/**
 * The shield rows: the visible common descriptors in their order, or the built-in list when there
 * are no descriptors. The state of each row comes from [state]. A row with no reported state is
 * "not available yet" and off.
 */
fun shieldItems(descriptors: List<FeatureDescriptor>, state: ProtectionState?): List<ShieldItem> {
    val reported = state?.shields.orEmpty().filter { it.sim == null }.associateBy { it.featureId }
    val shown = descriptors
        .filter { it.shield.visible && it.shield.group == ShieldGroup.COMMON }
        .sortedBy { it.shield.order }
    if (shown.isEmpty()) {
        return ShieldKey.entries.map { key ->
            item(key.featureId, key, null, null, key.icon, reported[key.featureId])
        }
    }
    return shown.map { descriptor ->
        val key = ShieldKey.of(descriptor.id)
        val icon = key?.icon ?: DEFAULT_ICON
        item(descriptor.id, key, descriptor.title, descriptor.summary, icon, reported[descriptor.id])
            .copy(category = categoryOf(descriptor.category))
    }
}

/** The Protect group of a descriptor category. A category that no group names goes to Network. */
fun categoryOf(category: FeatureCategory): ShieldCategoryKey = when (category) {
    FeatureCategory.LOCATION, FeatureCategory.LOCATION_PRIVACY -> ShieldCategoryKey.LOCATION
    FeatureCategory.SIM_STK, FeatureCategory.STK_MMI, FeatureCategory.SUPPLEMENTARY -> ShieldCategoryKey.CALLS_SIM
    FeatureCategory.TELEMETRY_IMS -> ShieldCategoryKey.TELEMETRY
    else -> ShieldCategoryKey.NETWORK
}

/**
 * Sets the end value of each row. A shield that cannot work says why. Otherwise a user override
 * (source "override" in the desired state, for the whole phone or any SIM) gives On or Off, and no
 * override gives the level default.
 */
fun withValues(items: List<ShieldItem>, overrides: Map<String, String>): List<ShieldItem> = items.map { item ->
    val value = when {
        item.availability == ShieldAvailability.NEEDS_LSPOSED -> ShieldValue.NEEDS_LSPOSED
        item.availability == ShieldAvailability.NOT_ON_THIS_PHONE -> ShieldValue.NOT_ON_PHONE
        item.availability == ShieldAvailability.NOT_AVAILABLE_YET -> ShieldValue.NOT_AVAILABLE
        item.availability == ShieldAvailability.HOOK_NOT_LINKED -> ShieldValue.HOOK_NOT_LINKED
        overrides[item.featureId] == VALUE_ON_TEXT -> ShieldValue.ON
        overrides[item.featureId] == VALUE_OFF_TEXT -> ShieldValue.OFF
        else -> ShieldValue.LEVEL_DEFAULT
    }
    item.copy(value = value)
}

private const val VALUE_ON_TEXT = "on"
private const val VALUE_OFF_TEXT = "off"

private fun item(
    featureId: String,
    key: ShieldKey?,
    title: StringRef?,
    summary: StringRef?,
    icon: String,
    reported: dev.nightjar.mast.core.api.read.ShieldState?,
): ShieldItem {
    val availability = when {
        reported == null -> ShieldAvailability.NOT_AVAILABLE_YET
        !reported.available -> ShieldAvailability.NOT_ON_THIS_PHONE
        else -> ShieldAvailability.AVAILABLE
    }
    return ShieldItem(
        featureId = featureId,
        key = key,
        title = title,
        summary = summary,
        icon = icon,
        on = availability == ShieldAvailability.AVAILABLE && reported?.enabled == true,
        availability = availability,
        blockedThisWeek = reported?.blockedThisWeek ?: 0,
    )
}

/** The "This week" card for the 7 days that end on [today]. Days without a count have no data. */
fun weekBlocks(state: ProtectionState, today: LocalDate): WeekBlocks {
    val counts = state.blockedPerDay.associate { it.day to it.count }
    val days = (DAYS_IN_WEEK - 1 downTo 0).map { back ->
        val day = today.minusDays(back.toLong())
        BlockedDay(day, counts[day])
    }
    return WeekBlocks(today, days, days.sumOf { (it.count ?: 0).toLong() })
}

private const val DAYS_IN_WEEK = 7
private const val DEFAULT_ICON = "shield"

/** A source of the Protect screen that can fail to read. */
enum class ProtectReadPart {
    /** The protection state: level, lockdown, week. */
    STATE,

    /** The feature descriptors behind the shield list. */
    SHIELDS,

    /** The live changes under "Applied now". */
    APPLIED,

    /** The allowed-radio matrix. */
    ALLOWED,

    /** The change log. */
    LOG,

    /** The place rules. */
    PLACES,

    /** The schedule rules. */
    SCHEDULE,
}
