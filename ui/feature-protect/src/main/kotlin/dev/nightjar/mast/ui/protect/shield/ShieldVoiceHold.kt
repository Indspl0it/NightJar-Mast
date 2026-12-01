package dev.nightjar.mast.ui.protect.shield

import kotlinx.coroutines.flow.Flow

/** Why 2G stays on for a SIM although the shield is on: the voice path is not ready. */
enum class ShieldVoiceHold {
    /** VoLTE is on, and the network has not yet said that voice calls registered. */
    WAITING_FOR_IMS,

    /** Voice calls are not registered on the SIM, so calls need 2G. */
    IMS_NOT_REGISTERED,

    /** NightJar cannot read or change the VoLTE switch of the SIM. */
    VOLTE_NOT_AVAILABLE,

    /** The user's own setting keeps VoLTE off on the SIM, so NightJar does not turn it on. */
    VOLTE_OFF_BY_USER,

    /** A call is active. NightJar makes no change during a call, so it waits for the end of the call. */
    CALL_ACTIVE,
}

/**
 * Tells the shield sheet of 2G why 2G stays on for a SIM. The app binds it; until then the sheet
 * shows no line.
 */
fun interface ShieldVoiceHolds {
    /**
     * The hold of the sheet of [featureId] for the SIM [simIndex] (null for the whole phone: the
     * first SIM that has one), or null when nothing holds. A new value comes at each change. It
     * never throws, except for cancellation.
     */
    fun hold(featureId: String, simIndex: Int?): Flow<ShieldVoiceHold?>
}
