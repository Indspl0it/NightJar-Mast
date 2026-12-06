package dev.nightjar.mast.core.api.model.tower

import dev.nightjar.mast.core.api.model.AreaKey
import dev.nightjar.mast.core.api.model.CellKeys
import dev.nightjar.mast.core.api.model.detection.SignalClass
import dev.nightjar.mast.core.api.read.TrustReason

/**
 * The state of one tower in the list of known towers.
 *
 * - [NEW]: the phone saw the tower on fewer than [TowerStateRules.KNOWN_DAYS] calendar days.
 * - [KNOWN]: the phone saw the tower on [TowerStateRules.KNOWN_DAYS] or more calendar days, or the
 *   user marked it as trusted.
 * - [SUSPECT]: Suspicious-level evidence names this tower. The app shows it and never avoids it.
 * - [UNTRUSTED]: Threat-level evidence names this tower, or the user marked it as untrusted. The
 *   automatic block (see the auto-block package) acts on this state only.
 *
 * Storage uses [key], never the entry order.
 *
 * @since apiLevel 1
 */
public enum class TowerState(public val key: String) {
    NEW("new"),
    KNOWN("known"),
    SUSPECT("suspect"),
    UNTRUSTED("untrusted"),
    ;

    /** @since apiLevel 1 */
    public companion object {
        /** The state with the stored [key], or null when no state has it. */
        public fun fromKey(key: String): TowerState? = entries.firstOrNull { it.key == key }
    }
}

/**
 * Who set the state of a tower.
 *
 * [USER] means the user marked the tower by hand. That mark always wins and stays until the user
 * removes it. [APP] means the app set the state from evidence.
 *
 * Storage uses [key], never the entry order.
 *
 * @since apiLevel 1
 */
public enum class TowerStateSetter(public val key: String) {
    APP("app"),
    USER("user"),
    ;

    /** @since apiLevel 1 */
    public companion object {
        /** The setter with the stored [key], or null when no setter has it. */
        public fun fromKey(key: String): TowerStateSetter? = entries.firstOrNull { it.key == key }
    }
}

/**
 * The user's own mark on a tower.
 *
 * @since apiLevel 1
 */
public enum class UserTowerMark {
    /** The user marked the tower as trusted. */
    TRUSTED,

    /** The user marked the tower as untrusted. */
    UNTRUSTED,
}

/**
 * How many distinct signals of each class name one tower. A signal counts once, with its strongest
 * class, the same way the incident verdict counts it. Corroboration signals do not count.
 *
 * @property strong the strong signals.
 * @property medium the medium signals.
 * @property weak the weak signals.
 * @since apiLevel 1
 */
public data class TowerEvidence(
    public val strong: Int = 0,
    public val medium: Int = 0,
    public val weak: Int = 0,
) {
    init {
        require(strong >= 0 && medium >= 0 && weak >= 0) { "An evidence count cannot be negative." }
    }

    /** True when no signal names the tower. */
    public val isEmpty: Boolean get() = strong == 0 && medium == 0 && weak == 0

    public companion object {
        /** The evidence that the distinct signals of [classes] make. Other classes are left out. */
        public fun of(classes: Iterable<SignalClass>): TowerEvidence {
            var strong = 0
            var medium = 0
            var weak = 0
            for (signalClass in classes) {
                when (signalClass) {
                    SignalClass.STRONG -> strong++
                    SignalClass.MEDIUM -> medium++
                    SignalClass.WEAK -> weak++
                    SignalClass.CORROBORATION -> Unit
                }
            }
            return TowerEvidence(strong, medium, weak)
        }
    }
}

/**
 * The stored state of one tower that the app or the user set and that stays until the user removes it.
 *
 * Only [TowerState.UNTRUSTED] is stored by the app. It never clears by itself: only the user removes
 * it. A user mark is stored in the tower trust stages (see the tower trust store) and is not a
 * [TowerStateMark].
 *
 * @property cellKey the tower, in the canonical cell key text form (see [CellKeys]).
 * @property state the stored state. Only [TowerState.UNTRUSTED] is stored today.
 * @property setBy who set the state.
 * @property areaKey the area where the state was set, or null when the app knew no area then.
 * @property setAtMs when the state was set, in UTC epoch milliseconds.
 * @since apiLevel 1
 */
public data class TowerStateMark(
    public val cellKey: String,
    public val state: TowerState,
    public val setBy: TowerStateSetter,
    public val areaKey: AreaKey?,
    public val setAtMs: Long,
) {
    init {
        require(CellKeys.isValid(cellKey)) { "A tower state needs a canonical cell key: $cellKey" }
        require(setAtMs >= 0) { "A time cannot be before the epoch: $setAtMs" }
    }
}

/**
 * The resolved state of one tower.
 *
 * @property state the state.
 * @property setBy [TowerStateSetter.USER] when the user's own mark decides, else [TowerStateSetter.APP].
 * @property reason why the tower has this state.
 * @since apiLevel 1
 */
public data class TowerStateResult(
    public val state: TowerState,
    public val setBy: TowerStateSetter,
    public val reason: TrustReason,
)

/**
 * The rules that give the state of a tower. Pure: no clock, no store.
 *
 * Order, first match wins:
 * 1. The user marked the tower as untrusted: [TowerState.UNTRUSTED], set by the user.
 * 2. The user marked the tower as trusted: [TowerState.KNOWN], set by the user.
 * 3. The app stored an untrusted mark for the tower earlier: [TowerState.UNTRUSTED]. It stays.
 * 4. The evidence of the tower makes a verdict (see [stateOfEvidence]): [TowerState.UNTRUSTED] or
 *    [TowerState.SUSPECT].
 * 5. The phone saw the tower on [KNOWN_DAYS] or more calendar days: [TowerState.KNOWN].
 * 6. The phone saw the tower on fewer days: [TowerState.NEW].
 *
 * A tower that the phone never saw has no state: [resolve] gives null.
 *
 * @since apiLevel 1
 */
public object TowerStateRules {
    /** The phone knows a tower after it saw it on this many distinct calendar days. */
    public const val KNOWN_DAYS: Int = 3

    /**
     * The state that [evidence] makes, or null when it is not enough for a state. The table of the
     * incident verdict, applied to one tower:
     * - Untrusted: 2 strong signals, or 1 strong and 1 medium, or 1 strong and 2 weak.
     * - Suspect: 1 strong signal, or 2 medium, or 1 medium and 1 weak.
     * - Nothing else gives a state. Weak signals alone never do.
     */
    public fun stateOfEvidence(evidence: TowerEvidence): TowerState? = when {
        evidence.strong >= 2 -> TowerState.UNTRUSTED
        evidence.strong >= 1 && evidence.medium >= 1 -> TowerState.UNTRUSTED
        evidence.strong >= 1 && evidence.weak >= 2 -> TowerState.UNTRUSTED
        evidence.strong == 1 -> TowerState.SUSPECT
        evidence.medium >= 2 -> TowerState.SUSPECT
        evidence.medium >= 1 && evidence.weak >= 1 -> TowerState.SUSPECT
        else -> null
    }

    /**
     * The state of a tower, or null when the phone never saw it ([seen] false) and nothing else names it.
     *
     * @param userMark the user's own mark, or null for none.
     * @param appUntrusted true when the app stored an untrusted mark for the tower earlier.
     * @param evidence the signals that name the tower now.
     * @param seenDays the calendar days on which the phone saw the tower.
     * @param seen true when the phone has any record of the tower.
     */
    public fun resolve(
        userMark: UserTowerMark?,
        appUntrusted: Boolean,
        evidence: TowerEvidence,
        seenDays: Int,
        seen: Boolean,
    ): TowerStateResult? {
        if (userMark == UserTowerMark.UNTRUSTED) {
            return TowerStateResult(TowerState.UNTRUSTED, TowerStateSetter.USER, TrustReason.USER_UNTRUSTED)
        }
        if (userMark == UserTowerMark.TRUSTED) {
            return TowerStateResult(TowerState.KNOWN, TowerStateSetter.USER, TrustReason.USER_TRUSTED)
        }
        if (appUntrusted) {
            return TowerStateResult(TowerState.UNTRUSTED, TowerStateSetter.APP, TrustReason.APP_UNTRUSTED)
        }
        when (stateOfEvidence(evidence)) {
            TowerState.UNTRUSTED ->
                return TowerStateResult(TowerState.UNTRUSTED, TowerStateSetter.APP, TrustReason.LINKED_INCIDENT)
            TowerState.SUSPECT ->
                return TowerStateResult(TowerState.SUSPECT, TowerStateSetter.APP, TrustReason.SUSPECT_EVIDENCE)
            else -> Unit
        }
        if (!seen && seenDays <= 0) return null
        return if (seenDays >= KNOWN_DAYS) {
            TowerStateResult(TowerState.KNOWN, TowerStateSetter.APP, TrustReason.FAMILIAR)
        } else {
            TowerStateResult(TowerState.NEW, TowerStateSetter.APP, TrustReason.NEW_CELL)
        }
    }
}
