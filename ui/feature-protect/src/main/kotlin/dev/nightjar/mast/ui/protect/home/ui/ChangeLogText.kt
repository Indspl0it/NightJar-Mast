package dev.nightjar.mast.ui.protect.home.ui

import android.content.Context
import dev.nightjar.mast.core.api.model.policy.Level
import dev.nightjar.mast.core.api.read.ChangeEntry
import dev.nightjar.mast.core.api.read.ChangeOutcome
import dev.nightjar.mast.core.api.read.ChangeSource
import dev.nightjar.mast.ui.design.component.kit.NjRowStatus
import dev.nightjar.mast.ui.design.component.protect.ChangeLogEntry
import dev.nightjar.mast.ui.protect.R
import dev.nightjar.mast.ui.protect.lockdown.lockdownLevelRes
import java.time.ZoneId
import java.util.Locale

/**
 * The kit entry of one logged change, in plain words.
 *
 * - The old and new value show as words ("On", "Off"). A value key that has no word shows with spaces
 *   in place of underscores. A change whose old value NightJar did not save has no old value.
 * - The source says who started the change: You, Level, Rule or Attack. A rule or attack source adds its name.
 * - A change that was read back shows the read-back time. A held change and a failed change show their
 *   status word and no read-back time. The scope adds what a held change waited for (a call, the
 *   hook, a modem restart) or the failure cause of its reason key.
 *
 * @param title the name of the feature. Callers resolve it, because the log holds only an ID.
 */
fun changeLogEntryOf(
    context: Context,
    entry: ChangeEntry,
    title: String,
    zone: ZoneId,
    locale: Locale,
): ChangeLogEntry = ChangeLogEntry(
    time = dayClockText(entry.atMs, zone, locale),
    change = title,
    oldValue = entry.fromValue?.let { entryValueWord(context, entry.featureId, it) },
    newValue = entryValueWord(context, entry.featureId, entry.toValue),
    source = sourceWord(context, entry),
    readBack = entry.readbackMs?.let { context.getString(R.string.protect_read_back, clockText(it, zone)) },
    status = when (entry.outcome) {
        ChangeOutcome.READ_BACK -> NjRowStatus.Applied
        ChangeOutcome.HELD -> NjRowStatus.Held
        ChangeOutcome.FAILED -> NjRowStatus.Failed
    },
    scope = listOfNotNull(
        entry.sim?.let { simName(context, it) } ?: context.getString(R.string.protect_all_sims),
        outcomeNote(context, entry),
    ).joinToString(" · "),
)

/** The cause of a held or failed change: what it waited for, or the failure cause of its reason key. */
internal fun outcomeNote(context: Context, entry: ChangeEntry): String? = when (entry.outcome) {
    ChangeOutcome.READ_BACK -> null
    ChangeOutcome.HELD -> context.getString(heldLogRes(entry.heldReason))
    ChangeOutcome.FAILED -> failureText(context, entry.failureReason)
}

/** The value word of [featureId]. A protection level change shows the level name (Detect, Prevent, Lockdown). */
internal fun entryValueWord(context: Context, featureId: String, key: String): String {
    val level = if (featureId == LEVEL_FEATURE) Level.fromKey(key) else null
    return level?.let { context.getString(it.lockdownLevelRes()) } ?: valueWord(context, key)
}

private const val LEVEL_FEATURE = "level"

/** The word of a journal value key. "on" and "off" have words. Another key shows with spaces. */
fun valueWord(context: Context, key: String): String = when (key) {
    "on" -> context.getString(R.string.protect_value_on)
    "off" -> context.getString(R.string.protect_value_off)
    else -> key.replace('_', ' ').replaceFirstChar { it.uppercase() }
}

/** The source word of a change. A rule or attack name follows the word when the log has one. */
fun sourceWord(context: Context, entry: ChangeEntry): String {
    val base = when (entry.source) {
        ChangeSource.YOU -> context.getString(R.string.protect_source_you)
        ChangeSource.LEVEL -> context.getString(R.string.protect_source_level)
        ChangeSource.RULE -> context.getString(R.string.protect_source_rule)
        ChangeSource.ATTACK -> context.getString(R.string.protect_source_attack)
    }
    val detail = entry.sourceDetail?.takeIf { it.isNotBlank() } ?: return base
    return if (entry.source == ChangeSource.YOU) base else "$base · $detail"
}
