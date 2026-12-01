package dev.nightjar.mast.quality.control

import dev.nightjar.mast.core.api.event.EventBus
import dev.nightjar.mast.core.api.service.control.BridgeControl
import dev.nightjar.mast.core.api.service.detection.CapabilityRegistry
import dev.nightjar.mast.dal.api.capability.AvailabilityStatus
import dev.nightjar.mast.quality.perf.AlertLatencyProbe

/**
 * Builds the state dump of the control provider as JSON. It only reads: current values of state
 * flows and counters. It never calls a method that changes state.
 *
 * A service that is absent gives `{"bound":false}`. A read that throws gives `"error"` with the
 * exception class name, never a guessed value.
 */
public object ControlDump {
    /** The most capabilities that one capabilities answer lists. */
    public const val MAX_LISTED_CAPABILITIES: Int = 256

    public fun build(
        notifierBound: Boolean,
        bus: EventBus?,
        bridge: BridgeControl?,
        elapsedRealtimeMs: Long,
    ): String = ControlJson.obj(
        "ok" to true,
        "elapsedRealtimeMs" to elapsedRealtimeMs,
        "notifier" to mapOf("bound" to notifierBound),
        "bus" to section(bus) { busFields(it) },
        "bridge" to section(bridge) { mapOf("state" to it.state.value.name) },
    )

    /** The samples of the alert latency probe. A null latency means no trigger was seen. */
    public fun alerts(probe: AlertLatencyProbe): String {
        val (samples, dropped) = probe.snapshot()
        return ControlJson.obj(
            "ok" to true,
            "dropped" to dropped,
            "samples" to samples.map {
                mapOf("sim" to it.sim, "latencyMs" to it.latencyMs, "postedElapsedMs" to it.postedElapsedMs)
            },
        )
    }

    /**
     * The tier, the matched profile and the capabilities that are not available, with their
     * reasons, at most [MAX_LISTED_CAPABILITIES] of them. A registry that no module binds gives
     * `{"bound":false}`. A read that throws gives the exception class name.
     */
    public fun capabilities(registry: CapabilityRegistry?): String = ControlJson.obj(
        "ok" to true,
        "capabilities" to section(registry) { capabilityFields(it) },
    )

    private fun capabilityFields(registry: CapabilityRegistry): Map<String, Any?> {
        val notAvailable = registry.availability.value.entries
            .filter { it.value.status != AvailabilityStatus.AVAILABLE }
            .sortedBy { it.key.value }
        return mapOf(
            // Null means no probe ran yet: unknown, never the best tier.
            "tier" to registry.tier.value?.name,
            "profileId" to registry.profile.value?.profileId,
            "notAvailableCount" to notAvailable.size,
            "notAvailable" to notAvailable.take(MAX_LISTED_CAPABILITIES).map { (id, availability) ->
                mapOf("id" to id.value, "status" to availability.status.name, "reason" to availability.reasonKey)
            },
        )
    }

    private fun busFields(bus: EventBus): Map<String, Any?> {
        val stats = bus.stats.value
        return mapOf(
            "published" to stats.published,
            "dropped" to stats.dropped,
            "reorderWindowMs" to stats.reorderWindowMs,
            "lagMs" to stats.lagMs,
        )
    }

    private fun <T : Any> section(service: T?, fields: (T) -> Map<String, Any?>): Map<String, Any?> {
        if (service == null) return mapOf("bound" to false)
        return mapOf("bound" to true) + readSafely { fields(service) }
    }

    private fun readSafely(read: () -> Map<String, Any?>): Map<String, Any?> = try {
        read()
    } catch (e: Exception) {
        mapOf("error" to e.javaClass.simpleName)
    }
}
