package dev.nightjar.mast.ui.design.component.protect

import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.ui.res.stringResource
import dev.nightjar.mast.ui.design.R
import dev.nightjar.mast.ui.design.component.verdict.spokenLabel

/*
 * Models and pure rules of the protect components. They hold no Compose state, so plain unit tests
 * check them without a device.
 */

/** A part of the radio that an action changes. */
enum class RadioTouch {
    /** The allowed network types, for example 2G off. */
    NetworkType,

    /** The identity the phone sends to the network. */
    Identity,

    /** Location data the phone sends or allows. */
    Location,
}

/** The protection level of the phone. */
enum class ProtectLevel(internal val icon: String, internal val touches: Set<RadioTouch>) {
    /** Alerts only. It changes nothing on the radio. */
    Watch(icon = "visibility", touches = emptySet()),

    /** Blocks risky networks and alerts. */
    Guard(icon = "shield", touches = setOf(RadioTouch.NetworkType)),

    /** Only encrypted 4G and 5G. */
    Lockdown(icon = "lock", touches = setOf(RadioTouch.NetworkType)),
}

/** Resource of the label of this level. */
internal fun ProtectLevel.labelRes(): Int = when (this) {
    ProtectLevel.Watch -> R.string.design_protect_level_watch
    ProtectLevel.Guard -> R.string.design_protect_level_guard
    ProtectLevel.Lockdown -> R.string.design_protect_level_lockdown
}

/** Resource of the one-line meaning of [level]. A null level is not known. */
internal fun levelLineRes(level: ProtectLevel?): Int = when (level) {
    ProtectLevel.Watch -> R.string.design_protect_level_watch_line
    ProtectLevel.Guard -> R.string.design_protect_level_guard_line
    ProtectLevel.Lockdown -> R.string.design_protect_level_lockdown_line
    null -> R.string.design_protect_level_unknown_line
}

/**
 * The UI view of one shield. The feature module builds it from the feature descriptor.
 *
 * @property icon a name from the bundled symbol font, for example `signal_cellular_off`.
 * @property title the shield name, for example "Block 2G". It must not be blank.
 * @property line one line that says what the shield does, for example "Drop networks that turn it off".
 * @property touches the parts of the radio the shield changes when it is on. Empty for alert-only shields.
 */
@Immutable
data class ShieldDescriptor(
    val icon: String,
    val title: String,
    val line: String,
    val touches: Set<RadioTouch>,
)

/** The state of one shield. */
sealed interface ShieldState {
    /** This phone can use the shield. [on] is the current switch value. */
    data class Available(val on: Boolean) : ShieldState

    /** This phone cannot use the shield, for example "Needs LSPosed". A blank reason shows a default line. */
    data class Inactive(val reason: String) : ShieldState

    /** The app cannot read the shield state. */
    data object Unknown : ShieldState
}

/** Why a shield switch is off or not enabled. */
internal sealed interface ShieldNote {
    /** Nothing to say. */
    data object None : ShieldNote

    /** This phone cannot use the shield. */
    data class Inactive(val reason: String) : ShieldNote

    /** The app cannot read the shield. */
    data object Unknown : ShieldNote
}

/** What a shield switch shows and allows. */
internal data class ShieldSwitch(val checked: Boolean, val enabled: Boolean, val note: ShieldNote)

/**
 * The switch of a shield in [state].
 *
 * - An inactive or unknown shield shows off and is disabled.
 * - An available shield shows its value and can always be turned on or off.
 */
internal fun shieldSwitch(state: ShieldState): ShieldSwitch =
    when (state) {
        is ShieldState.Inactive -> ShieldSwitch(checked = false, enabled = false, note = ShieldNote.Inactive(state.reason.trim()))
        ShieldState.Unknown -> ShieldSwitch(checked = false, enabled = false, note = ShieldNote.Unknown)
        is ShieldState.Available -> ShieldSwitch(checked = state.on, enabled = true, note = ShieldNote.None)
    }

/**
 * The supporting text of a shield row: the shield line, then the note. An inactive or unknown shield
 * shows only the note, because the shield line does not apply. Blank parts are dropped.
 */
internal fun shieldLines(line: String, note: ShieldNote, noteText: String?): List<String> {
    val parts = when (note) {
        is ShieldNote.Inactive, ShieldNote.Unknown -> listOf(noteText)
        ShieldNote.None -> listOf(line)
    }
    return parts.mapNotNull { it?.trim()?.takeIf(String::isNotEmpty) }
}

/** The shield name to show and speak. A blank title falls back to a generic shield name. */
@Composable
internal fun shieldTitle(descriptor: ShieldDescriptor): String =
    descriptor.title.trim().ifEmpty { stringResource(R.string.design_protect_shield_untitled) }

/**
 * The spoken name of a shield switch: the shield name, then the reason when the switch is disabled,
 * so TalkBack users hear why it does not respond.
 */
internal fun shieldSwitchLabel(title: String, noteText: String?): String =
    if (noteText.isNullOrBlank()) title else spokenLabel(title, noteText)

/** The kind of a tower pin on the map. */
enum class TowerPinKind {
    /** A tower this phone used before. It shows a filled disc. */
    Known,

    /** A tower not seen before. It shows a ring. */
    New,

    /** A tower linked to an alert. It shows a rounded square. */
    Alert,
}

/** The shape drawn for a pin of this kind. */
internal fun TowerPinKind.shape(): CellPinShape = when (this) {
    TowerPinKind.Known -> CellPinShape.Known
    TowerPinKind.New -> CellPinShape.New
    TowerPinKind.Alert -> CellPinShape.Incident
}

/** Resource of the spoken name of a pin of this kind. */
internal fun TowerPinKind.descriptionRes(): Int = when (this) {
    TowerPinKind.Known -> R.string.design_protect_pin_known
    TowerPinKind.New -> R.string.design_protect_pin_new
    TowerPinKind.Alert -> R.string.design_protect_pin_alert
}

/** True when a pin of this kind shows the NEW badge. Only a tower not seen before has it. */
internal val TowerPinKind.hasNewBadge: Boolean
    get() = this == TowerPinKind.New
