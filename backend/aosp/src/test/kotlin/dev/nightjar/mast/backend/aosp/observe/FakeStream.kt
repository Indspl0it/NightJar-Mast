package dev.nightjar.mast.backend.aosp.observe

import dev.nightjar.mast.dal.api.capability.Availability
import dev.nightjar.mast.dal.api.capability.AvailabilityConfidence
import dev.nightjar.mast.dal.api.capability.AvailabilityStatus
import dev.nightjar.mast.dal.api.capability.CapabilityId
import dev.nightjar.mast.dal.api.capability.CapabilityReasons
import dev.nightjar.mast.dal.api.capability.InstallLevel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.onCompletion
import kotlinx.coroutines.flow.onStart
import kotlinx.coroutines.flow.receiveAsFlow
import nightjar.contract.v1.NormalizedEvent

/** A stream with scripted probe results and events. */
internal class FakeStream(
    override val name: String,
    override val capabilities: Set<CapabilityId>,
) : AospStream {
    /** The probe answer. The default reports every capability available. */
    var probeCall: suspend () -> Map<CapabilityId, Availability> = { capabilities.associateWith { available() } }

    /** Builds the flow of one collection. The default reads [channel]. */
    var eventsCall: (Long) -> Flow<NormalizedEvent> = { channel.receiveAsFlow() }

    val channel: Channel<NormalizedEvent> = Channel(Channel.UNLIMITED)
    val conditionFlow: MutableStateFlow<StreamCondition> = MutableStateFlow(StreamCondition.OK)
    var droppedCount: Long = 0L

    /** The `since` value of each collection, in order. */
    val sinceValues: MutableList<Long> = mutableListOf()
    var open: Int = 0
    var probes: Int = 0

    override suspend fun probe(): Map<CapabilityId, Availability> {
        probes += 1
        return probeCall()
    }

    override fun events(sinceWallMs: Long): Flow<NormalizedEvent> {
        sinceValues += sinceWallMs
        return eventsCall(sinceWallMs)
            .onStart { open += 1 }
            .onCompletion { open -= 1 }
    }

    override val condition: Flow<StreamCondition> = conditionFlow

    override val dropped: Long
        get() = droppedCount

    fun send(event: NormalizedEvent) {
        channel.trySend(event)
    }
}

internal fun available(): Availability = Availability(
    status = AvailabilityStatus.AVAILABLE,
    reasonKey = "cap_desc_test",
    requiredLevel = null,
    confidence = AvailabilityConfidence.PROBED,
)

internal fun needsLsposed(): Availability = Availability(
    status = AvailabilityStatus.NEEDS_INSTALL,
    reasonKey = CapabilityReasons.NEEDS_LSPOSED,
    requiredLevel = InstallLevel.L3,
    confidence = AvailabilityConfidence.PROBED,
)

internal fun needsPermission(): Availability = Availability(
    status = AvailabilityStatus.NEEDS_PERMISSION,
    reasonKey = "cap_desc_test",
    requiredLevel = null,
    confidence = AvailabilityConfidence.PROBED,
)

internal fun event(seq: Long, sim: Int = 0, wallMs: Long = 1_000L): NormalizedEvent =
    NormalizedEvent(seq = seq, sim = sim, backend = "aosp", ts_wall_ms = wallMs)
