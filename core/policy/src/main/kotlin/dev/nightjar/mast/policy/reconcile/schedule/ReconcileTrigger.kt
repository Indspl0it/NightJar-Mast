package dev.nightjar.mast.policy.reconcile.schedule

import dev.nightjar.mast.core.api.service.control.ReconcileReason
import dev.nightjar.mast.dal.api.plugin.SimSlot

/**
 * Why a reconcile run starts. The run gets every cause that came in since the previous run, so the
 * drift report can name the trigger that found a difference.
 *
 * @property key The stable lower-case key for logs and drift events.
 */
enum class TriggerCause(val key: String) {
    /** The app started, or the bridge started at boot. */
    BOOT("boot"),

    /** A desired value of the policy changed. */
    DESIRED_STATE_CHANGED("desired_state_changed"),

    /** A SIM was added or removed, its serial number changed, or the slots were swapped. */
    SIM_CHANGED("sim_changed"),

    /** The modem restarted, so the modem settings must be checked again. */
    MODEM_RESTART("modem_restart"),

    /** The phone build or the modem firmware build changed (a system update). */
    OTA("ota"),

    /** A policy trigger started or ended. */
    TRIGGER("trigger"),

    /**
     * A hook in the phone or system process linked to this app, or reported a new hook. The changes
     * that waited for a hook run now.
     */
    HOOK_READY("hook_ready"),

    /** The available capabilities changed. */
    CAPABILITY_CHANGED("capability_changed"),

    /** The last call ended. The changes that were skipped during the call run now. */
    CALL_ENDED("call_ended"),

    /** The user asked for a run. */
    USER("user"),

    /**
     * The radio came on again (airplane mode off, or a radio power-on). Some OEM services send
     * their own modem settings again at each radio power-on, so the settings are checked again.
     */
    RADIO_ON("radio_on"),

    /**
     * A SIM is registered on a network again after a modem restart, a SIM change or a time without
     * service. A modem restart makes the phone process load the SIM and its settings again, and the
     * pass at the restart event can come before that load. This pass checks the settings once the
     * phone is ready, so a value that the load reset is put back then, with no timer.
     */
    PHONE_READY("phone_ready"),
    ;

    companion object {
        /** The cause for a reason of the reconciler API. */
        fun of(reason: ReconcileReason): TriggerCause = when (reason) {
            ReconcileReason.BOOT -> BOOT
            ReconcileReason.POLICY_CHANGED -> DESIRED_STATE_CHANGED
            ReconcileReason.TRIGGER -> TRIGGER
            ReconcileReason.MODEM_RESTART -> MODEM_RESTART
            ReconcileReason.SIM_CHANGED -> SIM_CHANGED
            ReconcileReason.CAPABILITY_CHANGED -> CAPABILITY_CHANGED
            ReconcileReason.CALL_ENDED -> CALL_ENDED
            // No periodic source exists any more. A caller that still asks for PERIODIC gets an automatic
            // run, never a user run: a user run would mark the changes as the user's own taps.
            ReconcileReason.PERIODIC -> TRIGGER
            ReconcileReason.USER -> USER
        }
    }
}

/**
 * One request for a reconcile run.
 *
 * @property cause Why the run is needed.
 * @property sim The SIM to check, or null for every SIM that the roster lists.
 */
data class ReconcileTrigger(val cause: TriggerCause, val sim: SimSlot? = null)
