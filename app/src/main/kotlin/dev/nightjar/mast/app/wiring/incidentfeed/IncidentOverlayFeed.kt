package dev.nightjar.mast.app.wiring.incidentfeed

import dev.nightjar.mast.app.wiring.resume.ResumeSignal
import dev.nightjar.mast.core.api.model.detection.Incident
import dev.nightjar.mast.core.api.model.policy.Level
import dev.nightjar.mast.core.api.model.policy.PolicyState
import dev.nightjar.mast.core.api.read.IncidentChange
import dev.nightjar.mast.core.api.read.IncidentUpdate
import dev.nightjar.mast.core.api.security.NjLog
import dev.nightjar.mast.dal.api.plugin.SimSlot
import dev.nightjar.mast.policy.model.FeatureValue
import dev.nightjar.mast.policy.triggers.incident.IncidentOverlays
import dev.nightjar.mast.policy.triggers.incident.ReactionContext
import dev.nightjar.mast.policy.triggers.incident.ReactiveFeature
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.launch
import java.util.concurrent.atomic.AtomicLong

/**
 * Feeds the incident changes of the correlator to the reactive incident overlays.
 *
 * - A new or changed incident goes to [IncidentOverlays.onIncident] with the context at that time:
 *   the effective level of each SIM of the incident and of the device, and the radio-off opt-in.
 * - A closed incident goes to [IncidentOverlays.onIncidentClosed] ("back to normal").
 *
 * Unknown never reads safe: a level that cannot be read is left out of the map, and the table then
 * starts nothing for that SIM.
 *
 * Levels: the effective level of a SIM is its stored level, or Lockdown while its lockdown is on.
 * A lockdown of the device puts every SIM of the incident in Lockdown.
 *
 * Failures: an update that fails is logged and counted, and the next update still runs. A change
 * stream that fails or ends is collected again at the next [resume] event. Changes made while the stream was
 * down are not replayed; an open incident gets its overlays at its next update.
 *
 * @param updates the incident change stream. Called again after each failure.
 * @param overlays the reactive incident overlays.
 * @param policy reads the stored policy state of one slot.
 * @param radioOffOptedIn true when the user opted in to airplane mode on attack.
 * @param wallMs the wall clock.
 * @param resume the events after which a failed or ended stream is collected again.
 */
class IncidentOverlayFeed(
    private val updates: () -> Flow<IncidentUpdate>,
    private val overlays: IncidentOverlays,
    private val policy: suspend (SimSlot) -> PolicyState,
    private val radioOffOptedIn: () -> Boolean,
    private val wallMs: () -> Long,
    private val resume: ResumeSignal,
) {
    private val failed = AtomicLong(0L)

    /** The number of updates and stream runs that failed. */
    val failures: Long
        get() = failed.get()

    /** Starts the feed in [scope]. */
    fun start(scope: CoroutineScope): Job = scope.launch {
        resume.runOnEachEvent(
            onFailure = { e ->
                NjLog.w(TAG, "The incident changes cannot be read. The feed waits for the next event.", e)
                failed.incrementAndGet()
            },
        ) {
            updates().collect { handle(it) }
            // The stream ended without an error. Count it, then wait for an event.
            failed.incrementAndGet()
        }
    }

    /** Applies one incident change. It never throws, except for cancellation. */
    suspend fun handle(update: IncidentUpdate) {
        try {
            val incident = update.incident
            when (update.change) {
                IncidentChange.CLOSED -> overlays.onIncidentClosed(incident.id, wallMs())
                IncidentChange.OPENED, IncidentChange.UPDATED -> overlays.onIncident(incident, context(incident))
            }
        } catch (e: CancellationException) {
            throw e
        } catch (@Suppress("TooGenericExceptionCaught") e: Exception) {
            failed.incrementAndGet()
            NjLog.w(TAG, "An incident change could not be applied to the overlays.", e)
        }
    }

    /** The reaction context for [incident] now. */
    internal suspend fun context(incident: Incident): ReactionContext = ReactionContext(
        levels = levels(incident.sims),
        radioOffOptedIn = safe { radioOffOptedIn() } == true,
        nowMs = wallMs(),
    )

    /** The effective level of each slot in [sims] and of the device. A slot that cannot be read is left out. */
    private suspend fun levels(sims: Set<SimSlot>): Map<SimSlot, Level> {
        val device = read(SimSlot.DEVICE)
        val out = LinkedHashMap<SimSlot, Level>()
        device?.let { out[SimSlot.DEVICE] = it.effectiveLevel }
        for (sim in sims.asSequence().filterNot { it.isDevice }.take(MAX_SIMS)) {
            val level = if (device?.lockdown != null) Level.LOCKDOWN else read(sim)?.effectiveLevel
            if (level != null) out[sim] = level
        }
        return out
    }

    private suspend fun read(sim: SimSlot): PolicyState? = try {
        policy(sim)
    } catch (e: CancellationException) {
        throw e
    } catch (@Suppress("TooGenericExceptionCaught") e: Exception) {
        NjLog.w(TAG, "The level of slot ${sim.index} cannot be read. It counts as not known.", e)
        null
    }

    private inline fun <T> safe(block: () -> T): T? = try {
        block()
    } catch (@Suppress("TooGenericExceptionCaught") e: RuntimeException) {
        null
    }

    companion object {
        private const val TAG: String = "IncidentOverlayFeed"

        /** More SIMs than a phone can have. */
        const val MAX_SIMS: Int = 8

        /**
         * True when the user overrides for the device opt in to airplane mode on attack: the
         * radio kill switch is set to "automatic". "On" and "Off" are not an opt-in to the
         * reaction, and no override is no opt-in.
         */
        fun radioOffOptIn(deviceOverrides: Map<String, FeatureValue>): Boolean =
            deviceOverrides[ReactiveFeature.RADIO_OFF.featureKey] is FeatureValue.Auto
    }
}
