package dev.nightjar.mast.backend.aosp.sim

import android.telephony.TelephonyManager
import dev.nightjar.mast.dal.api.model.Plmn

/** `TelephonyManager.SIM_STATE_LOADED`, a system constant that the public SDK hides. */
internal const val SIM_STATE_LOADED: Int = 10

/** `TelephonyManager.SIM_STATE_PRESENT`, a system constant that the public SDK hides. */
internal const val SIM_STATE_PRESENT: Int = 11

/**
 * Builds the reading of one slot from plain framework values.
 *
 * [simState] is `TelephonyManager.getSimState(slot)`. The subscription values come from the active
 * subscription of the slot and are null when the slot has none. Rules:
 * - A ready card without a subscription record is still loading, so it is [CardPresence.UNKNOWN].
 *   The subscription listener fires when the record arrives.
 * - A subscription record with an unknown or not-ready card state means the card is present.
 * - An absent state together with a subscription record is contradictory, so it is unknown.
 * - In airplane mode some devices power the card down and report it absent. An absent state is
 *   then unknown, so airplane mode never reads as a removed SIM.
 */
internal fun slotReading(
    slot: Int,
    simState: Int,
    airplaneMode: Boolean,
    subscriptionId: Int?,
    iccid: String?,
    embedded: Boolean,
    mcc: String?,
    mnc: String?,
): SimSlotReading {
    val hasSubscription = subscriptionId != null
    val presence = when (val state = cardPresence(simState)) {
        CardPresence.ABSENT -> if (airplaneMode || hasSubscription) CardPresence.UNKNOWN else CardPresence.ABSENT
        CardPresence.UNKNOWN -> if (hasSubscription) CardPresence.PRESENT else CardPresence.UNKNOWN
        CardPresence.PRESENT ->
            if (!hasSubscription && simState.loadsSubscription()) CardPresence.UNKNOWN else state
    }
    val present = presence == CardPresence.PRESENT
    return SimSlotReading(
        slot = slot,
        presence = presence,
        subscriptionId = if (present) subscriptionId else null,
        iccid = if (present) iccid else null,
        esim = present && embedded,
        homePlmn = if (present) plmnOrNull(mcc, mnc) else null,
    )
}

/** Card presence for one `TelephonyManager.SIM_STATE_*` value. Unknown values are unknown. */
internal fun cardPresence(simState: Int): CardPresence = when (simState) {
    TelephonyManager.SIM_STATE_ABSENT -> CardPresence.ABSENT
    TelephonyManager.SIM_STATE_PIN_REQUIRED,
    TelephonyManager.SIM_STATE_PUK_REQUIRED,
    TelephonyManager.SIM_STATE_NETWORK_LOCKED,
    TelephonyManager.SIM_STATE_READY,
    TelephonyManager.SIM_STATE_PERM_DISABLED,
    TelephonyManager.SIM_STATE_CARD_IO_ERROR,
    TelephonyManager.SIM_STATE_CARD_RESTRICTED,
    SIM_STATE_LOADED,
    SIM_STATE_PRESENT,
    -> CardPresence.PRESENT
    else -> CardPresence.UNKNOWN
}

/**
 * True for card states after which the framework creates a subscription record. Locked, disabled
 * and faulty cards may never get one, so they count as present without it.
 */
private fun Int.loadsSubscription(): Boolean =
    this == TelephonyManager.SIM_STATE_READY || this == SIM_STATE_LOADED || this == SIM_STATE_PRESENT

private fun plmnOrNull(mcc: String?, mnc: String?): Plmn? {
    if (mcc == null || mnc == null) return null
    return try {
        Plmn(mcc, mnc)
    } catch (e: IllegalArgumentException) {
        null
    }
}
