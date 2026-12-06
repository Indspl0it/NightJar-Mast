package dev.nightjar.mast.policy.reconcile.servicelost

import dev.nightjar.mast.core.api.event.EventBus
import dev.nightjar.mast.core.api.event.EventFilter
import dev.nightjar.mast.core.api.event.EventType
import dev.nightjar.mast.dal.api.plugin.SimSlot
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import java.util.concurrent.ConcurrentHashMap
import nightjar.contract.v1.EnforcementEvent
import nightjar.contract.v1.NormalizedEvent
import nightjar.contract.v1.RegistrationState

/**
 * Puts back the NightJar changes that can disturb the radio of one SIM: the network type mask, the
 * 2G enable reason, a cell avoid, a re-registration and the like. The app binds it to the journal
 * revert of the enforcement runtime. A revert never waits and never asks a cooldown.
 */
fun interface RadioChangeReverter {
    /**
     * Puts back the open radio changes of [sim]. Returns true when every change is back (or was
     * already back). Returns false when a change stays, so the caller keeps the notice and says so.
     * It must not throw, except for cancellation.
     */
    suspend fun revert(sim: SimSlot): Boolean
}

/** The quiet notice "SIM lost service after a NightJar change". The app shows it. */
interface ServiceLostNotices {
    /**
     * Shows the notice of [sim]. [featureId] names the NightJar change that came before the loss.
     * A second call for the same SIM replaces the notice.
     */
    fun show(sim: SimSlot, featureId: String)

    /** Replaces the notice of [sim] with one that says the put-back failed. The notice stays. */
    fun putBackFailed(sim: SimSlot)

    /** Removes the notice of [sim]. Removing a notice that is not shown does nothing. */
    fun clear(sim: SimSlot)
}

/**
 * Tells the user when a SIM loses service right after a NightJar radio change.
 *
 * NightJar repairs nothing by itself. It shows one quiet notice, "SIM lost service after a NightJar
 * change", with the action "put the change back" ([RadioChangeReverter] runs on that tap). The
 * notice goes away when the SIM has service again or has no SIM card.
 *
 * The cause is found from event times only. The signal of a radio change is the device-wide copy of
 * its enforcement events: the runtime publishes every radio change of a SIM a second time with the
 * SIM index -1 and the target `feature/simN` (N is the SIM). Only a change that was applied while
 * the SIM was in service counts: a change that was refused, aborted or failed, and a change that
 * came while the SIM was already out of service, are not the cause. The loss must come after the
 * change, at most [lookbackNs] later. The notice names the change. A SIM with no coverage and no
 * change of NightJar gets no notice. There is no timer: the notice shows on the registration event
 * that reports the loss.
 *
 * A put-back turns the features that it put back off in the settings of the user (the user's choice
 * is the wanted state), so nothing applies the same change again. There is no hidden hold.
 *
 * A change that [ignoresChange] names is not a cause. The app uses it for the automatic tower block,
 * which lifts itself and tells the user itself when the SIM loses service.
 */
class ServiceLostWatcher(
    private val bus: EventBus,
    private val notices: ServiceLostNotices,
    private val lookbackNs: Long = LOOKBACK_NS,
    private val ignoresChange: (featureId: String, sim: Int) -> Boolean = { _, _ -> false },
) {
    // The collector is the only writer of a watch.
    private class SimWatch {
        /** The elapsed time at which the SIM went out of service, or null while it is in service. */
        var outSinceNs: Long? = null

        /** The elapsed time of the last NightJar radio change that was applied in service, or null. */
        var changeNs: Long? = null

        /** The feature of that change. */
        var changeFeature: String? = null

        /** True while the notice of the SIM is shown. */
        var shown: Boolean = false
    }

    private val watches = ConcurrentHashMap<Int, SimWatch>()

    /** Starts the watch in [scope]. Cancel the returned job to stop it. Call it one time. */
    fun start(scope: CoroutineScope): Job = scope.launch {
        val filter = EventFilter(types = setOf(EventType.REGISTRATION_STATE, EventType.ENFORCEMENT_EVENT))
        bus.events(filter).collect { event -> onEvent(event) }
    }

    private fun onEvent(event: NormalizedEvent) {
        event.registration_state?.let { onRegistration(event.sim, it, event.ts_elapsed_ns) }
        val change = event.enforcement_event ?: return
        if (event.sim != SimSlot.DEVICE.index) return
        // Only a change that ran counts. A refused, aborted or failed change did not touch the radio.
        if (change.phase != EnforcementEvent.Phase.PHASE_APPLIED) return
        // A real device-wide target reads `sim-1`. Only the copy of a SIM radio change names a SIM.
        val sim = simOfTarget(change.target)?.takeIf { it >= 0 } ?: return
        // A change that has its own notice (the automatic tower block tells the user itself, and lifts
        // itself on a loss of service) is never the cause that this watcher names: the user gets one
        // message for it, not two.
        if (ignoresChange(change.feature_id, sim)) return
        val watch = watches.getOrPut(sim) { SimWatch() }
        // A SIM that is already out of service did not lose service because of this change.
        if (watch.outSinceNs != null) return
        watch.changeNs = event.ts_elapsed_ns
        watch.changeFeature = change.feature_id
    }

    private fun onRegistration(sim: Int, state: RegistrationState, atNs: Long) {
        if (sim < 0) return
        val watch = watches.getOrPut(sim) { SimWatch() }
        when {
            !state.sim_present || state.state in IN_SERVICE -> {
                watch.outSinceNs = null
                if (watch.shown) {
                    watch.shown = false
                    notices.clear(SimSlot(sim))
                }
            }
            state.state in OUT_OF_SERVICE -> {
                if (watch.outSinceNs == null) watch.outSinceNs = atNs
                evaluate(sim, watch)
            }
            else -> Unit
        }
    }

    /** Shows the notice when the SIM is out of service and a NightJar radio change is close to the loss. */
    private fun evaluate(sim: Int, watch: SimWatch) {
        if (watch.shown) return
        val outSince = watch.outSinceNs ?: return
        val change = watch.changeNs ?: return
        val feature = watch.changeFeature ?: return
        if (outSince < change || outSince - change > lookbackNs) return
        watch.shown = true
        notices.show(SimSlot(sim), feature)
    }

    internal companion object {
        /** A radio change counts as the cause of a loss that follows it within two minutes. */
        const val LOOKBACK_NS: Long = 120_000_000_000L

        private const val SIM_MARK: String = "/sim"

        private val IN_SERVICE = setOf(
            RegistrationState.State.STATE_REGISTERED_HOME,
            RegistrationState.State.STATE_REGISTERED_ROAMING,
        )

        private val OUT_OF_SERVICE = setOf(
            RegistrationState.State.STATE_SEARCHING,
            RegistrationState.State.STATE_DENIED,
            RegistrationState.State.STATE_LIMITED_SERVICE,
            RegistrationState.State.STATE_EMERGENCY_ONLY,
            RegistrationState.State.STATE_NO_SERVICE,
            RegistrationState.State.STATE_DEREGISTERED,
        )

        /** The SIM index in a target text `feature/simN`, or null when the text has none. */
        fun simOfTarget(target: String): Int? {
            val at = target.lastIndexOf(SIM_MARK)
            if (at < 0) return null
            return target.substring(at + SIM_MARK.length).toIntOrNull()
        }
    }
}
