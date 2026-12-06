package dev.nightjar.mast.hook.host

import dev.nightjar.mast.dal.api.capability.Availability
import dev.nightjar.mast.dal.api.capability.AvailabilityConfidence
import dev.nightjar.mast.dal.api.capability.AvailabilityStatus
import dev.nightjar.mast.dal.api.capability.CapabilityCatalog
import dev.nightjar.mast.dal.api.capability.CapabilityId
import dev.nightjar.mast.dal.api.capability.CapabilityReasons
import dev.nightjar.mast.dal.api.capability.InstallLevel
import dev.nightjar.mast.dal.api.model.ObservationConfig
import dev.nightjar.mast.dal.api.model.ProbeContext
import dev.nightjar.mast.dal.api.model.ProviderHealth
import dev.nightjar.mast.dal.api.plugin.CORE_API_LEVEL
import dev.nightjar.mast.dal.api.plugin.PluginMeta
import dev.nightjar.mast.dal.api.plugin.SimSlot
import dev.nightjar.mast.dal.api.provider.ObservationProvider
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.onSubscription
import kotlinx.coroutines.flow.takeWhile
import nightjar.contract.v1.NormalizedEvent

/**
 * Publishes the events of the hooked processes to the event bus. The app contributes it with a
 * Hilt `@IntoSet` binding of [ObservationProvider], built on [HookHost.hub]. Only `:app` wires it.
 *
 * Events arrive from several hooked processes, each with its own numbering, so the provider gives
 * every event its own sequence number: it starts at [ObservationConfig.fromSeq] (or 1) and grows
 * by 1 for each published event. Events that arrive while the provider is stopped are not kept:
 * the hooks keep their own buffer only while the app is not connected.
 *
 * Health: [ProviderHealth.State.RUNNING] while at least one hooked process is registered,
 * [ProviderHealth.State.DEGRADED] with the reason [CapabilityReasons.NEEDS_LSPOSED] while none
 * is. The dropped count is the sum of the events the hooks dropped, the sequence gaps and the
 * events that a slow collector lost because the buffer of this provider was full.
 */
class HookObservationProvider(
    private val hub: HookHub,
    private val wallClockMs: () -> Long = System::currentTimeMillis,
) : ObservationProvider {
    private class Run(val id: Long, val config: ObservationConfig) {
        var nextSeq: Long = config.fromSeq?.coerceAtLeast(1) ?: 1
    }

    /** Every item names its run, so a lost end marker cannot let an old collector read a new run. */
    private sealed interface Item {
        val runId: Long

        class Event(override val runId: Long, val event: NormalizedEvent) : Item

        class End(override val runId: Long) : Item
    }

    private val lock = Any()
    private var runCounter = 0L
    private var delivered = 0L
    private var lastEventWallMs: Long? = null

    /** Events of this provider that a slow collector could not take: the buffer was full. */
    private var droppedByProvider = 0L
    private val run = MutableStateFlow<Run?>(null)
    // A full buffer makes tryEmit fail (no drop-oldest), so each lost event is counted.
    private val items = MutableSharedFlow<Item>(extraBufferCapacity = BUFFER_EVENTS)
    private val mutableHealth = MutableStateFlow(ProviderHealth.STOPPED)

    override val backendId: String = BACKEND_ID

    override val meta: PluginMeta = PluginMeta(
        id = PLUGIN_ID,
        version = 1,
        apiLevels = CORE_API_LEVEL..CORE_API_LEVEL,
        requires = setOf(LSPOSED_PHONE),
        provides = setOf(LSPOSED_PHONE) + HookCapabilities.ALL,
    )

    override val health: StateFlow<ProviderHealth> = mutableHealth.asStateFlow()

    init {
        hub.setEventListener { _, event -> offer(event) }
        hub.setProcessListener(::updateHealth)
    }

    /**
     * Each hook that installed in a hooked process supplies its capability ([HookCapabilities]). The
     * hooks in the phone process are available when that process registered. Without a
     * registration the reason is the missing LSPosed module. Below install level 3 LSPosed is
     * not part of the install, so the capability needs that level.
     */
    override suspend fun probe(ctx: ProbeContext): Map<CapabilityId, Availability> {
        val phoneHooked = hub.processes.value.any { it.processName == PHONE_PROCESS }
        val availability = when {
            phoneHooked -> Availability(
                AvailabilityStatus.AVAILABLE,
                CapabilityCatalog.descriptionKeyFor(LSPOSED_PHONE),
                InstallLevel.L3,
                AvailabilityConfidence.PROBED,
            )
            ctx.installLevel != InstallLevel.L3 -> Availability(
                AvailabilityStatus.NEEDS_INSTALL,
                CapabilityReasons.NEEDS_LSPOSED,
                InstallLevel.L3,
                AvailabilityConfidence.DECLARED,
            )
            else -> Availability(
                AvailabilityStatus.UNAVAILABLE,
                CapabilityReasons.NEEDS_LSPOSED,
                InstallLevel.L3,
                AvailabilityConfidence.PROBED,
            )
        }
        // A hook that installed in any hooked process supplies the capability of its events. The
        // hook-free probe of the framework can find that closed and name the LSPosed module as the
        // way to get it: this claim is that way, and it wins when the hook is there.
        val fromHooks = HookCapabilities.of(hub.processes.value.flatMap { it.hookIds }).associateWith { capability ->
            Availability(
                AvailabilityStatus.AVAILABLE,
                CapabilityCatalog.descriptionKeyFor(capability),
                null,
                AvailabilityConfidence.PROBED,
            )
        }
        return fromHooks + (LSPOSED_PHONE to availability)
    }

    /** Starts publishing. A second start ends the open stream and starts a new one. */
    override suspend fun start(config: ObservationConfig) {
        val previous: Run?
        synchronized(lock) {
            previous = run.value
            runCounter++
            run.value = Run(runCounter, config)
            delivered = 0
            droppedByProvider = 0
        }
        previous?.let { items.tryEmit(Item.End(it.id)) }
        updateHealth()
    }

    /** Stops publishing. Hooks are not changed: they only observe and buffer on their side. */
    override suspend fun stop() {
        val previous = synchronized(lock) {
            val current = run.value
            run.value = null
            current
        }
        previous?.let { items.tryEmit(Item.End(it.id)) }
        mutableHealth.value = ProviderHealth.STOPPED
    }

    /**
     * Cold: waits for [start], then emits the events of that run until [stop] or the next start.
     * Every collector receives the events that arrive after it subscribes.
     */
    override fun events(): Flow<NormalizedEvent> = flow {
        val current = run.filterNotNull().first()
        items
            .onSubscription {
                // The run ended between the wait above and the subscription.
                if (run.value?.id != current.id) emit(Item.End(current.id))
            }
            .takeWhile { it.runId == current.id && it !is Item.End }
            .collect { item -> if (item is Item.Event) emit(item.event) }
    }

    /** Takes one accepted event from the hub. Filters by SIM, numbers it and publishes it. */
    internal fun offer(event: NormalizedEvent) {
        synchronized(lock) {
            val current = run.value ?: return
            val sims = current.config.sims
            if (sims.isNotEmpty() && event.sim != SimSlot.DEVICE.index && sims.none { it.index == event.sim }) return
            val numbered = event.copy(seq = current.nextSeq)
            current.nextSeq++
            if (items.tryEmit(Item.Event(current.id, numbered))) {
                delivered++
                lastEventWallMs = wallClockMs()
            } else {
                droppedByProvider++
            }
        }
        updateHealth()
    }

    private fun updateHealth() {
        val processes = hub.processes.value
        synchronized(lock) {
            if (run.value == null) return
            val dropped = processes.sumOf { it.droppedByHook + it.sequenceGaps } + droppedByProvider
            mutableHealth.value = ProviderHealth(
                state = if (processes.isEmpty()) ProviderHealth.State.DEGRADED else ProviderHealth.State.RUNNING,
                eventsDelivered = delivered,
                eventsDropped = dropped,
                lastEventWallMs = lastEventWallMs,
                reasonKey = if (processes.isEmpty()) CapabilityReasons.NEEDS_LSPOSED else null,
            )
        }
    }

    companion object {
        const val BACKEND_ID: String = "hook"
        const val PLUGIN_ID: String = "hook_observation"
        const val PHONE_PROCESS: String = "com.android.phone"

        /** Events kept for a slow collector. The oldest go first above it. */
        const val BUFFER_EVENTS: Int = 1024

        val LSPOSED_PHONE: CapabilityId = CapabilityId("sys.lsposed.phone")
    }
}
