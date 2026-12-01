package dev.nightjar.mast.app.wiring.callcontext

/** The call state of one subscription, from the public framework call state. */
enum class CallState {
    /** No call on this subscription. */
    IDLE,

    /** An incoming call rings. */
    RINGING,

    /** A call is dialling, active or on hold. */
    OFFHOOK,
}

/** Stops one registration. Safe to call more than once. Never throws. */
fun interface Registration {
    /** Stops the registration. */
    fun close()
}

/**
 * Registers for the framework call state of each subscription. The listener gets the current state
 * soon after the registration, and a null state when a subscription goes away. The key -1 is the
 * default manager, which also covers calls without a SIM. Throws when the registration fails, for
 * example when the phone state permission is missing.
 */
fun interface CallStateSource {
    /** Starts the registration. */
    fun register(listener: (key: Int, state: CallState?) -> Unit): Registration
}
