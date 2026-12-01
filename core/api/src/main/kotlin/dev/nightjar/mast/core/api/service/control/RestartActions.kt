package dev.nightjar.mast.core.api.service.control

/**
 * How one restart action ended.
 *
 * @since apiLevel 1
 */
public enum class RestartOutcome {
    /** The part stopped and runs again. */
    DONE,

    /** Another restart action runs now. Nothing was done. Try again when it ends. */
    ALREADY_RUNNING,

    /** The root shell did not start, or the root manager refused it. Nothing was done. */
    NO_ROOT,

    /**
     * The phone has no such part: no modem processor in the remote processor list, or no
     * running phone process. Nothing was done.
     */
    NOT_FOUND,

    /** The restart started, but the part did not report that it runs again in time. */
    FAILED,

    /** A call is active on the phone. Nothing was done: NightJar makes no change during a call. */
    CALL_ACTIVE,
}

/**
 * The restart actions for power users: restart the modem, or restart the phone process.
 *
 * An action runs at once, except while a call is active: then it does nothing and gives
 * [RestartOutcome.CALL_ACTIVE]. It runs to its end, also when the caller is cancelled, so the part
 * is never left stopped.
 *
 * The actions write nothing to the modem memory, the NV items or the modem file system. They use
 * fixed root commands only.
 *
 * @since apiLevel 1
 */
public interface RestartActions {
    /**
     * Stops the modem processor and starts it again. The phone has no mobile service for some
     * seconds. The app then reads the modem again.
     */
    public suspend fun restartModem(): RestartOutcome

    /**
     * Stops the phone process (`com.android.phone`). The system starts it again at once. The phone
     * has no mobile service for some seconds.
     */
    public suspend fun restartPhoneProcess(): RestartOutcome
}
