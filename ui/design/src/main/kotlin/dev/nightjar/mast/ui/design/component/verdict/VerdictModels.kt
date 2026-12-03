package dev.nightjar.mast.ui.design.component.verdict

import androidx.annotation.StringRes
import androidx.compose.runtime.Immutable
import dev.nightjar.mast.ui.design.R
import dev.nightjar.mast.ui.design.glyph.HeroKind
import dev.nightjar.mast.ui.design.glyph.VerdictKind

/*
 * Plain models of the verdict and status components. The design module does not depend on the core
 * API, so feature modules map their read models onto these types. Every mapping rule that decides
 * what the user reads as "safe" lives here, in pure functions that unit tests check.
 */

/**
 * The verdict of an incident or a check, as the components show it.
 *
 * [code] is the same stored code as the verdict of the core API: 0 info, 1 suspicious, 2 likely
 * attack. Map with [fromCode], never by entry order.
 */
enum class VerdictLevel(val code: Int) {
    /** Threat. */
    LikelyAttack(2),

    /** Suspicious. */
    WorthALook(1),

    /** Information only. Nothing needs attention. */
    Info(0),
    ;

    companion object {
        /** The level with this stored [code], or null when no level has it. */
        fun fromCode(code: Int): VerdictLevel? = entries.firstOrNull { it.code == code }
    }
}

/** How well the app can see the modem now. It mirrors the monitoring state of the core API. */
enum class Monitoring {
    /** The data sources start. There is no data yet. */
    Starting,

    /** All required data sources send data. */
    Live,

    /** Some data sources send no data. */
    Degraded,
}

/** What the verdict hero shows. Get it from [heroStateOf], so the hero agrees with the evidence. */
enum class HeroState {
    /** Monitoring is live, every check could see its data, and nothing needs attention. */
    AllClear,

    /** The strongest verdict is suspicious. */
    WorthALook,

    /** The strongest verdict is threat. */
    LikelyAttack,

    /** The data sources start. Nothing is known yet. */
    Starting,

    /** Nothing needs attention, but monitoring runs with part of its data. This is not a clear result. */
    Partial,

    /** The verdict has a code this app version does not know. This is not a clear result. */
    UnknownVerdict,
}

/**
 * The hero state for a status screen. The hero agrees with the evidence:
 * - The strongest of [verdict] and the verdicts of flagged [checks] decides. A verdict that needs
 *   attention always wins, also when monitoring is not live: evidence that the app did see stays true.
 * - With nothing that needs attention, the result is [HeroState.AllClear] when monitoring is
 *   [Monitoring.Live]. A check that is [CheckStatus.NotSeen] shows its own row, and it does not block
 *   the all clear: data that this phone does not show is a limit, not a fault. A fault shows only
 *   on proof: a flagged check, or monitoring that is not live.
 *
 * @param verdict the one verdict of the status, or null when nothing needs attention.
 * @param monitoring how well the app can see the modem now.
 * @param checks the states of the checks on the screen.
 */
fun heroStateOf(verdict: VerdictLevel?, monitoring: Monitoring, checks: List<CheckStatus>): HeroState {
    val strongest = (listOfNotNull(verdict) + checks.mapNotNull { (it as? CheckStatus.Flagged)?.verdict })
        .maxByOrNull { it.code }
    return when (strongest) {
        VerdictLevel.LikelyAttack -> HeroState.LikelyAttack
        VerdictLevel.WorthALook -> HeroState.WorthALook
        VerdictLevel.Info, null -> when (monitoring) {
            Monitoring.Starting -> HeroState.Starting
            Monitoring.Degraded -> HeroState.Partial
            Monitoring.Live -> HeroState.AllClear
        }
    }
}

/**
 * The hero state from a stored verdict code, for example the code of the core verdict. A null code
 * means no verdict. A code that [VerdictLevel.fromCode] does not know gives
 * [HeroState.UnknownVerdict], never a clear result.
 */
fun heroStateOfCode(verdictCode: Int?, monitoring: Monitoring, checks: List<CheckStatus>): HeroState {
    if (verdictCode == null) return heroStateOf(null, monitoring, checks)
    val level = VerdictLevel.fromCode(verdictCode) ?: return HeroState.UnknownVerdict
    return heroStateOf(level, monitoring, checks)
}

/** True only for [HeroState.AllClear]. No other state may read as safe. */
val HeroState.readsSafe: Boolean get() = this == HeroState.AllClear

/** The hero shape of this state. States that are not a verdict use the neutral monitoring shape. */
internal fun HeroState.heroKind(): HeroKind = when (this) {
    HeroState.AllClear -> HeroKind.Ok
    HeroState.WorthALook -> HeroKind.Warn
    HeroState.LikelyAttack -> HeroKind.Bad
    HeroState.Starting, HeroState.Partial, HeroState.UnknownVerdict -> HeroKind.Health
}

/** The word TalkBack reads first for this state. */
@StringRes
internal fun HeroState.wordRes(): Int = when (this) {
    HeroState.AllClear -> R.string.design_verdict_word_all_clear
    HeroState.WorthALook -> R.string.design_verdict_word_worth_a_look
    HeroState.LikelyAttack -> R.string.design_verdict_word_likely_attack
    HeroState.Starting -> R.string.design_verdict_word_starting
    HeroState.Partial -> R.string.design_verdict_word_partial
    HeroState.UnknownVerdict -> R.string.design_verdict_word_unknown_verdict
}

/** The glyph of this verdict level. */
internal fun VerdictLevel.glyphKind(): VerdictKind = when (this) {
    VerdictLevel.LikelyAttack -> VerdictKind.Bad
    VerdictLevel.WorthALook -> VerdictKind.Warn
    VerdictLevel.Info -> VerdictKind.Info
}

/** The word of this verdict level. */
@StringRes
internal fun VerdictLevel.wordRes(): Int = when (this) {
    VerdictLevel.LikelyAttack -> R.string.design_verdict_word_likely_attack
    VerdictLevel.WorthALook -> R.string.design_verdict_word_worth_a_look
    VerdictLevel.Info -> R.string.design_verdict_word_info
}

/** The optional tonal action under the hero. */
@Immutable
data class HeroAction(val label: String, val onClick: () -> Unit)

/** The state of one check row. It mirrors the check state of the core API. */
@Immutable
sealed interface CheckStatus {
    /** The app could see the data, and the check found nothing. */
    data object Clear : CheckStatus

    /** The check found something with this [verdict]. */
    data class Flagged(val verdict: VerdictLevel) : CheckStatus

    /** The phone does not show the data to the app. The row says so; it is a limit, not a fault. */
    data object NotSeen : CheckStatus
}

/** The glyph of a check row in this state. A check that could not see its data shows the neutral ring. */
internal fun CheckStatus.glyphKind(): VerdictKind = when (this) {
    CheckStatus.Clear -> VerdictKind.Ok
    is CheckStatus.Flagged -> verdict.glyphKind()
    CheckStatus.NotSeen -> VerdictKind.Info
}

/** The state word TalkBack reads after the check title. */
@StringRes
internal fun CheckStatus.wordRes(): Int = when (this) {
    CheckStatus.Clear -> R.string.design_verdict_check_clear
    is CheckStatus.Flagged -> verdict.wordRes()
    CheckStatus.NotSeen -> R.string.design_verdict_check_not_seen
}

/**
 * One row of [CheckList].
 *
 * @property title the check name, for example "Encryption".
 * @property line one line about today, for example "Off for 3 min on SIM 1". For a check that is not
 *   seen, this is the reason only: the row itself states that the check did not run.
 * @property status the state of the check.
 * @property onClick opens the details, or null when the row has no details.
 */
@Immutable
data class CheckItem(
    val title: String,
    val line: String,
    val status: CheckStatus,
    val onClick: (() -> Unit)? = null,
    val icon: String? = null,
)

/** Whether the connection of a SIM is encrypted, as the SIM row shows it. */
enum class Encryption {
    /** The connection is encrypted. */
    Encrypted,

    /** Encryption is off. */
    NotEncrypted,

    /** The app cannot see the encryption state on this phone. */
    Unknown,

    /**
     * The encryption state is out of sight because the modem logs of this phone are encrypted. A
     * neutral fact about the phone, never a fault.
     */
    ModemLogsEncrypted,
}

/**
 * Maps the nullable encryption flag of a SIM status. Encryption is on by default: an unseen state
 * ([encrypted] null) reads as [Encryption.Encrypted]. Only a proven unencrypted link shows as
 * [Encryption.NotEncrypted]. [modemLogsEncrypted] stays for callers and does not change the result.
 */
fun encryptionOf(encrypted: Boolean?, modemLogsEncrypted: Boolean = false): Encryption = when (encrypted) {
    true -> Encryption.Encrypted
    false -> Encryption.NotEncrypted
    null -> Encryption.Encrypted
}

/** The strength of one reason, shown by [StrengthMeter]. */
enum class Strength(val segments: Int) {
    /** One of three segments. */
    Weak(1),

    /** Two of three segments. */
    Medium(2),

    /** Three of three segments. */
    Strong(3),
}

/** Number of segments in a strength meter. */
internal const val METER_SEGMENTS: Int = 3

/** True when segment [index] (0 to 2) of a meter at [strength] is filled. */
internal fun isSegmentFilled(strength: Strength, index: Int): Boolean = index in 0 until strength.segments

/** The word of this strength. */
@StringRes
internal fun Strength.wordRes(): Int = when (this) {
    Strength.Weak -> R.string.design_verdict_strength_weak
    Strength.Medium -> R.string.design_verdict_strength_medium
    Strength.Strong -> R.string.design_verdict_strength_strong
}

/**
 * The spoken label of a group: the [word] first, then each other part that is not blank and not the
 * same as the word or a part before it (ignoring case). Each part ends with a full stop, unless it
 * already ends with a question mark or an exclamation mark.
 */
internal fun spokenLabel(word: String, vararg parts: String?): String {
    val out = mutableListOf<String>()
    (listOf(word) + parts.toList()).forEach { part ->
        val clean = part?.trim()?.trimEnd('.')?.trim().orEmpty()
        if (clean.isNotEmpty() && out.none { it.equals(clean, ignoreCase = true) }) out += clean
    }
    return out.joinToString(separator = " ") { part ->
        if (part.endsWith('?') || part.endsWith('!')) part else "$part."
    }
}
