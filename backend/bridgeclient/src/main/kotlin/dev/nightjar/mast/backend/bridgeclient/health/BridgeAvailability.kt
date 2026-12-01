package dev.nightjar.mast.backend.bridgeclient.health

import dev.nightjar.mast.backend.bridgeclient.ipc.BridgeHealth
import dev.nightjar.mast.backend.bridgeclient.ipc.BridgeState

/**
 * What the app can expect from the root bridge now. It adds the two absence states that the
 * connection state alone cannot show: no root, and a bridge without the modem DIAG service.
 *
 * The UI shows the degraded banner for [NO_ROOT] and [NO_DIAG]. The capability registry marks
 * the bridge capabilities unavailable with the matching reason (see [DegradedCapabilities]).
 */
enum class BridgeAvailabilityState {
    /** Nothing is known yet: the monitor did not start, or the root check runs. */
    UNKNOWN,

    /** Root is denied, absent, or the root check failed. The bridge is not started. */
    NO_ROOT,

    /** Root works and the bridge is starting or connecting. */
    CONNECTING,

    /** The bridge is up, but the device has no modem DIAG service. QMI and EFS2 can still work. */
    NO_DIAG,

    /** The bridge is up. [BridgeAvailability.diag] says whether DIAG was confirmed. */
    UP,

    /** The connection to the bridge is lost. The client tries again. */
    DOWN,

    /** The bridge refused this app. The client waits for an event (no timer) before it tries again. */
    REFUSED,

    /** The monitor was stopped. */
    STOPPED,
}

/**
 * The result of the root check.
 */
enum class RootCheck {
    /** `su` ran and the shell is root. */
    GRANTED,

    /** `su` exists, but the root manager or the user denied this app. */
    DENIED,

    /** There is no `su` on this device. */
    ABSENT,

    /** The check did not finish (timeout, error). It is treated as "no root". */
    UNKNOWN,
}

/**
 * Whether the device has the modem DIAG service, from the bridge probe.
 */
enum class DiagPresence {
    /** The probe found the DIAG command service on the modem router, or the DIAG device opened. */
    PRESENT,

    /** The probe ran and found neither. */
    ABSENT,

    /** No probe result yet. Capabilities stay as the registry probed them. */
    UNKNOWN,

    /**
     * The probe failed or did not answer in its time limit. This is a result, so the Health screen
     * leaves "starting" and says that the DIAG service was not seen. Capabilities stay as the
     * registry probed them, and the next session probes again.
     */
    NO_ANSWER,
}

/**
 * The published bridge availability.
 *
 * Unknown values stay unknown: [rootCheck] is null before the check finishes, [diag] is
 * [DiagPresence.UNKNOWN] until a probe of the current session answers.
 *
 * @property state The availability state.
 * @property reason A machine-readable reason: [BridgeAvailabilityReasons.NO_ROOT] for
 *   [BridgeAvailabilityState.NO_ROOT], [BridgeAvailabilityReasons.NO_DIAG] for
 *   [BridgeAvailabilityState.NO_DIAG], the client reason for DOWN and REFUSED, else null.
 * @property rootCheck The last root check result, or null before the first check finished.
 * @property diag The DIAG presence of the device.
 * @property connection The connection status of the bridge client. [BridgeHealth.INITIAL] when the
 *   bridge was never started.
 */
data class BridgeAvailability(
    val state: BridgeAvailabilityState,
    val reason: String? = null,
    val rootCheck: RootCheck? = null,
    val diag: DiagPresence = DiagPresence.UNKNOWN,
    val connection: BridgeHealth = BridgeHealth.INITIAL,
) {
    /** True when bridge events can arrive: the bridge is up, with or without DIAG. */
    val bridgeUp: Boolean
        get() = state == BridgeAvailabilityState.UP || state == BridgeAvailabilityState.NO_DIAG

    /** True for the states that show the degraded banner. */
    val degraded: Boolean
        get() = state == BridgeAvailabilityState.NO_ROOT || state == BridgeAvailabilityState.NO_DIAG

    companion object {
        /** The state before the monitor starts. */
        val INITIAL: BridgeAvailability = BridgeAvailability(BridgeAvailabilityState.UNKNOWN)

        /**
         * The availability for a root-granted session with [connection] and the known [diag].
         * An UP connection without DIAG becomes [BridgeAvailabilityState.NO_DIAG].
         */
        fun fromConnection(connection: BridgeHealth, diag: DiagPresence): BridgeAvailability {
            val state = when (connection.state) {
                BridgeState.UNKNOWN, BridgeState.CONNECTING -> BridgeAvailabilityState.CONNECTING
                BridgeState.UP ->
                    if (diag == DiagPresence.ABSENT) BridgeAvailabilityState.NO_DIAG else BridgeAvailabilityState.UP
                BridgeState.DOWN -> BridgeAvailabilityState.DOWN
                BridgeState.REFUSED -> BridgeAvailabilityState.REFUSED
                BridgeState.STOPPED -> BridgeAvailabilityState.STOPPED
            }
            val reason = when (state) {
                BridgeAvailabilityState.NO_DIAG -> BridgeAvailabilityReasons.NO_DIAG
                BridgeAvailabilityState.DOWN, BridgeAvailabilityState.REFUSED -> connection.reason
                else -> null
            }
            return BridgeAvailability(state, reason, RootCheck.GRANTED, diag, connection)
        }
    }
}

/** Reasons of [BridgeAvailability.reason], the same keys that the capability probe uses. */
object BridgeAvailabilityReasons {
    /** Root is denied, absent or not known. */
    const val NO_ROOT: String = "no_root"

    /** The bridge runs, but the device has no modem DIAG service. */
    const val NO_DIAG: String = "no_diag"
}
