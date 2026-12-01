package dev.nightjar.mast.policy.triggers.place

import dev.nightjar.mast.core.api.feature.FeatureDescriptor
import dev.nightjar.mast.core.api.feature.FeatureDescriptorSource
import dev.nightjar.mast.core.api.feature.PresetValue
import dev.nightjar.mast.core.api.model.policy.Level
import dev.nightjar.mast.core.api.read.SourceState
import dev.nightjar.mast.core.api.security.NjLog
import dev.nightjar.mast.core.api.service.detection.HealthRegistry
import dev.nightjar.mast.core.api.service.detection.PipelineHealth
import dev.nightjar.mast.core.api.trigger.PolicyOverlay
import dev.nightjar.mast.core.api.trigger.Trigger
import dev.nightjar.mast.core.api.trigger.TriggerKind
import dev.nightjar.mast.core.api.trigger.TriggerState
import dev.nightjar.mast.dal.api.plugin.CORE_API_LEVEL
import dev.nightjar.mast.dal.api.plugin.PluginMeta
import dev.nightjar.mast.policy.triggers.core.OverlayValues
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.flow.collectLatest
import javax.inject.Inject

/**
 * The place trigger: it applies the target of each saved place while the phone is inside it.
 *
 * The system watches the places. The trigger registers one system proximity alert per enabled
 * place and does nothing else: no timer, no fix polling and no satellite request. It wakes only
 * for an enter or an exit, a change of the places and a change of the location permission. With no
 * enabled place nothing is registered. Nothing about the place or the position leaves the phone.
 *
 * - When the location permission is gone, no alert runs, each place stays in its last state, and
 *   the trigger reports a health warning. Protection never ends without an exit from the system.
 *   The alerts start again when the permission comes back.
 * - A change of the places registers the alerts again. A place whose circle did not change keeps its
 *   state. A place whose circle changed starts again as outside, and the system reports it as entered
 *   when the phone is inside the new circle.
 * - After a restart every place starts as outside. The system reports each place that the phone is
 *   inside as entered, as soon as it has a position.
 * - When the phone is inside several places, the overlay holds the stricter value of each feature,
 *   and for values that cannot be compared the value of the place entered last.
 */
class PlaceTrigger @Inject constructor(
    private val places: PlaceSource,
    private val proximity: PlaceProximitySource,
    private val permission: PlacePermission,
    private val descriptors: FeatureDescriptorSource,
    private val health: HealthRegistry,
) : Trigger {
    override val meta: PluginMeta = PluginMeta(
        id = ID,
        version = 1,
        apiLevels = CORE_API_LEVEL..CORE_API_LEVEL,
        requires = emptySet(),
        provides = emptySet(),
    )

    override val kind: TriggerKind = TriggerKind.PLACE

    // The descriptors do not change while the app runs: loaded once, on first need.
    @Volatile
    private var levelValues: Map<Level, Map<String, PresetValue>>? = null

    override fun states(): Flow<TriggerState> = channelFlow {
        // The places the phone is inside, in the order it entered them.
        val inside = LinkedHashSet<String>()
        var current: List<Place> = emptyList()
        var last: TriggerState? = null
        var reported: PipelineHealth? = null

        suspend fun publish() {
            val state = stateOf(current, inside.toList())
            if (state != last) {
                send(state)
                last = state
            }
        }

        fun report(state: PipelineHealth) {
            if (state != reported) {
                reportHealth(state)
                reported = state
            }
        }

        places.places.collectLatest { list ->
            val wanted = list.filter { it.enabled }.distinctBy { it.id }.take(Place.MAX_PLACES)
            val before = current.associateBy { it.id }
            inside.retainAll { id -> wanted.any { it.id == id && before[id]?.sameCircleAs(it) == true } }
            current = wanted
            publish()
            if (wanted.isEmpty()) {
                // No place is set: the trigger works and has nothing to watch. That is the default,
                // not a fault, so it reads live with the reason as a limit line.
                report(PipelineHealth(SourceState.LIVE, HEALTH_NO_PLACES))
                return@collectLatest
            }
            permission.states().collectLatest { granted ->
                if (!granted) {
                    // Location is off or not granted: a choice of the user, not a fault.
                    report(PipelineHealth(SourceState.NOT_AVAILABLE, HEALTH_NO_LOCATION))
                    return@collectLatest
                }
                report(PipelineHealth(SourceState.LIVE))
                try {
                    proximity.transitions(wanted).collect { transition ->
                        if (wanted.none { it.id == transition.placeId }) return@collect
                        if (transition.entering) inside.add(transition.placeId) else inside.remove(transition.placeId)
                        publish()
                    }
                } catch (e: SecurityException) {
                    // The next change of the permission starts the alerts again.
                    NjLog.w(TAG, "The proximity alerts were refused.", e)
                    report(PipelineHealth(SourceState.DEGRADED, HEALTH_NO_LOCATION))
                }
            }
        }
    }

    private fun reportHealth(state: PipelineHealth) {
        try {
            health.report(HEALTH_COMPONENT, state)
        } catch (e: CancellationException) {
            throw e
        } catch (@Suppress("TooGenericExceptionCaught") e: Exception) {
            NjLog.w(TAG, "The place health cannot be reported.", e)
        }
    }

    private suspend fun stateOf(current: List<Place>, inside: List<String>): TriggerState {
        if (inside.isEmpty()) return TriggerState.inactive(REASON_IDLE)
        val byId = current.associateBy { it.id }
        val merged = LinkedHashMap<String, PresetValue>()
        for (id in inside) {
            val place = byId[id] ?: continue
            for ((key, value) in valuesOf(place.target)) {
                val before = merged[key]
                if (before == null || keepsNew(before, value)) merged[key] = value
            }
        }
        if (merged.isEmpty()) return TriggerState.inactive(REASON_NO_FEATURES)
        return TriggerState(
            active = true,
            overlay = PolicyOverlay(merged),
            reasonKey = REASON_ACTIVE,
            untilWallMs = null,
        )
    }

    /** True when [new] is stricter than [before], or the two cannot be compared (the later place wins). */
    private fun keepsNew(before: PresetValue, new: PresetValue): Boolean {
        val a = OverlayValues.featureValue(new) ?: return false
        val b = OverlayValues.featureValue(before) ?: return true
        val order = OverlayValues.compareStrictness(a, b) ?: return true
        return order > 0
    }

    private suspend fun valuesOf(target: PlaceTarget): Map<String, PresetValue> = when (target) {
        is PlaceTarget.ToValues -> target.values
        is PlaceTarget.ToLevel -> levels()[target.level].orEmpty()
    }

    private suspend fun levels(): Map<Level, Map<String, PresetValue>> {
        levelValues?.let { return it }
        val loaded = try {
            descriptors.descriptors()
        } catch (e: CancellationException) {
            throw e
        } catch (@Suppress("TooGenericExceptionCaught") e: Exception) {
            // Not cached: the next change tries again.
            NjLog.w(TAG, "The feature descriptors cannot be read. Level places wait.", e)
            return emptyMap()
        }
        val values = Level.entries.associateWith { level -> valuesAt(loaded, level) }
        levelValues = values
        return values
    }

    private fun valuesAt(list: List<FeatureDescriptor>, level: Level): Map<String, PresetValue> {
        val out = LinkedHashMap<String, PresetValue>()
        for (descriptor in list) {
            if (!Place.FEATURE_KEY.matches(descriptor.id) || descriptor.id in out) continue
            out[descriptor.id] = when (level) {
                Level.WATCH -> descriptor.presets.watch
                Level.GUARD -> descriptor.presets.guard
                Level.LOCKDOWN -> descriptor.presets.lockdown
            }
        }
        return out
    }

    companion object {
        /** The trigger ID. */
        const val ID: String = "place"

        /** The health component of the place trigger. */
        const val HEALTH_COMPONENT: String = "policy.place"

        const val REASON_ACTIVE: String = "policy_place_reason_active"
        const val REASON_IDLE: String = "policy_place_reason_idle"
        const val REASON_NO_FEATURES: String = "policy_place_reason_no_features"
        const val HEALTH_NO_LOCATION: String = "policy_place_health_no_location"
        const val HEALTH_NO_PLACES: String = "policy_place_health_no_places"

        private const val TAG: String = "PlaceTrigger"
    }
}
