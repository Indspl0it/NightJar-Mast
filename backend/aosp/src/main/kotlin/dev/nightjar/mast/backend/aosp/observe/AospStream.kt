package dev.nightjar.mast.backend.aosp.observe

import dev.nightjar.mast.backend.aosp.sim.SimChangeCollector
import dev.nightjar.mast.backend.aosp.sim.SimRead
import dev.nightjar.mast.backend.aosp.sim.SimStateSource
import dev.nightjar.mast.backend.aosp.telephony.TelephonyCollector
import dev.nightjar.mast.dal.api.capability.Availability
import dev.nightjar.mast.dal.api.capability.AvailabilityConfidence
import dev.nightjar.mast.dal.api.capability.AvailabilityStatus
import dev.nightjar.mast.dal.api.capability.CapabilityCatalog
import dev.nightjar.mast.dal.api.capability.CapabilityId
import dev.nightjar.mast.dal.api.capability.CapabilityReasons
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.withContext
import nightjar.contract.v1.NormalizedEvent

/** What a running collector reports about itself. */
internal enum class StreamCondition {
    /** The collector delivers events, or waits for the next one. */
    OK,

    /** The collector delivers events, but a part of its sources does not work. */
    DEGRADED,

    /** The collector can deliver no events now, for example because a permission is missing. */
    UNAVAILABLE,
}

/**
 * One collector of the AOSP backend, as the provider sees it.
 *
 * The provider probes each stream, starts the streams that can supply data and merges their
 * events into one flow.
 */
internal interface AospStream {
    /** A short, fixed name for the health state. It never contains an identifier. */
    val name: String

    /** The capabilities that this stream can supply. No two streams share a capability. */
    val capabilities: Set<CapabilityId>

    /**
     * Probes the capabilities of this stream. It can block, throw or never return. The provider
     * limits it with the probe timeout and treats each failure as "not verified".
     */
    suspend fun probe(): Map<CapabilityId, Availability>

    /**
     * The events of the stream. Cold: the collection opens the framework sources and its
     * cancellation closes them. [sinceWallMs] is the wall time from which a source that keeps
     * history publishes rows. The other streams ignore it.
     */
    fun events(sinceWallMs: Long): Flow<NormalizedEvent>

    /** The condition that the collector reports while it runs. */
    val condition: Flow<StreamCondition>

    /** The number of events that the sources of this stream dropped since the stream was made. */
    val dropped: Long
}

/** The telephony collector: cell, signal, network type and registration state. */
internal class TelephonyStream(
    private val collector: TelephonyCollector,
    private val readDispatcher: CoroutineDispatcher,
) : AospStream {
    override val name: String = "telephony"
    override val capabilities: Set<CapabilityId> = TelephonyCollector.CAPABILITIES

    override suspend fun probe(): Map<CapabilityId, Availability> = withContext(readDispatcher) { collector.probe() }

    override fun events(sinceWallMs: Long): Flow<NormalizedEvent> = collector.events()

    override val condition: Flow<StreamCondition> = collector.status.map { telephonyCondition(it.state) }

    override val dropped: Long
        get() = collector.dropped
}

/** The SIM-change collector. Its events carry only the keyed hash of the ICCID. */
internal class SimStream(
    private val collector: SimChangeCollector,
    private val source: SimStateSource,
    private val readDispatcher: CoroutineDispatcher,
) : AospStream {
    override val name: String = "sim"
    override val capabilities: Set<CapabilityId> = setOf(SIM_IDENTITY)

    /**
     * Reads all slots once. The reading stays in this function: only the availability leaves it,
     * so no ICCID reaches the probe result.
     */
    override suspend fun probe(): Map<CapabilityId, Availability> =
        withContext(readDispatcher) { mapOf(SIM_IDENTITY to simAvailability(source.read())) }

    override fun events(sinceWallMs: Long): Flow<NormalizedEvent> = collector.events()

    override val condition: Flow<StreamCondition> =
        combine(collector.status, collector.identityStoreFailed) { status, storeFailed -> simCondition(status, storeFailed) }

    /** The SIM-change collector reads all slots after each trigger, so it drops no event. */
    override val dropped: Long
        get() = 0L

    companion object {
        /** The SIM identity and SIM-change events. */
        val SIM_IDENTITY: CapabilityId = CapabilityId("obs.sim.identity")
    }
}

/**
 * A hook-free collector (non-framework location or carrier config).
 * These collectors report no condition: they run until the collection ends.
 */
internal class HookFreeStream(
    override val name: String,
    capability: CapabilityId,
    private val probeCall: suspend () -> Map<CapabilityId, Availability>,
    private val eventsCall: (Long) -> Flow<NormalizedEvent>,
    private val droppedCount: () -> Long = { 0L },
) : AospStream {
    override val capabilities: Set<CapabilityId> = setOf(capability)

    override suspend fun probe(): Map<CapabilityId, Availability> = probeCall()

    override fun events(sinceWallMs: Long): Flow<NormalizedEvent> = eventsCall(sinceWallMs)

    override val condition: Flow<StreamCondition> = flowOf(StreamCondition.OK)

    override val dropped: Long
        get() = droppedCount()
}

/** Maps the state of the telephony collector. A stopped or starting collector reports no problem. */
internal fun telephonyCondition(state: TelephonyCollector.State): StreamCondition = when (state) {
    TelephonyCollector.State.STOPPED,
    TelephonyCollector.State.STARTING,
    TelephonyCollector.State.RUNNING,
    -> StreamCondition.OK
    TelephonyCollector.State.DEGRADED -> StreamCondition.DEGRADED
    TelephonyCollector.State.UNAVAILABLE -> StreamCondition.UNAVAILABLE
}

/**
 * Maps the state of the SIM-change collector. A failed identity store counts as degraded: a SIM
 * swap while the app was off can then be missed.
 */
internal fun simCondition(status: SimChangeCollector.Status, identityStoreFailed: Boolean): StreamCondition =
    when (status) {
        SimChangeCollector.Status.PERMISSION_DENIED -> StreamCondition.UNAVAILABLE
        SimChangeCollector.Status.NO_TRIGGERS,
        SimChangeCollector.Status.READ_FAILED,
        -> StreamCondition.DEGRADED
        SimChangeCollector.Status.STOPPED,
        SimChangeCollector.Status.STARTING,
        SimChangeCollector.Status.RUNNING,
        -> if (identityStoreFailed) StreamCondition.DEGRADED else StreamCondition.OK
    }

/**
 * The availability of the SIM identity capability for one read of all slots.
 *
 * Slots with no card still give "available": the collector reports the insertion of a card. No
 * slot at all means the phone has no telephony. A failed read proves nothing, so it stays
 * unverified.
 */
internal fun simAvailability(read: SimRead): Availability = when (read) {
    is SimRead.Slots -> if (read.slots.isEmpty()) {
        Availability(
            status = AvailabilityStatus.UNAVAILABLE,
            reasonKey = CapabilityCatalog.descriptionKeyFor(SimStream.SIM_IDENTITY),
            requiredLevel = null,
            confidence = AvailabilityConfidence.PROBED,
        )
    } else {
        Availability(
            status = AvailabilityStatus.AVAILABLE,
            reasonKey = CapabilityCatalog.descriptionKeyFor(SimStream.SIM_IDENTITY),
            requiredLevel = null,
            confidence = AvailabilityConfidence.PROBED,
        )
    }
    SimRead.PermissionDenied -> Availability(
        status = AvailabilityStatus.NEEDS_PERMISSION,
        reasonKey = CapabilityCatalog.descriptionKeyFor(SimStream.SIM_IDENTITY),
        requiredLevel = null,
        confidence = AvailabilityConfidence.PROBED,
    )
    is SimRead.Failed -> notVerified()
}

/** The availability of a capability whose probe gave no answer. It never reads as available. */
internal fun notVerified(): Availability = Availability(
    status = AvailabilityStatus.UNVERIFIED,
    reasonKey = CapabilityReasons.UNVERIFIED,
    requiredLevel = null,
    confidence = AvailabilityConfidence.INFERRED,
)
