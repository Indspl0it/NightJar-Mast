package dev.nightjar.mast.backend.aosp.nfw

import dev.nightjar.mast.dal.api.capability.Availability
import dev.nightjar.mast.dal.api.capability.CapabilityId
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import nightjar.contract.v1.NormalizedEvent
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/**
 * Publishes non-framework location deliveries as `LocationRequest` events with source NFW.
 *
 * The collector only observes. It never answers, delays or changes a delivery, so emergency
 * location stays untouched. A delivery has no SIM, so every event is device-wide.
 */
public class NfwCollector(
    private val source: NfwSource,
    private val mapper: NfwMapper,
    private val stamper: EventStamper,
) {
    /** Reports whether the framework gives these deliveries to the app on this phone. */
    public suspend fun probe(timeout: Duration = DEFAULT_PROBE_TIMEOUT): Map<CapabilityId, Availability> {
        val access = probeSource(timeout) { source.probe() }
        return mapOf(CAPABILITY to hookFreeAvailability(CAPABILITY, access))
    }

    /** The events. Repeated reports of one delivery within one second give one event. */
    public fun events(): Flow<NormalizedEvent> = flow {
        val duplicates = RecentDuplicateFilter<NfwNotification>(DUPLICATE_WINDOW_NANOS)
        source.notifications().collect { notification ->
            val key = notification.copy(elapsedNanos = 0)
            if (!duplicates.isDuplicate(key, notification.elapsedNanos)) {
                emit(stamper.envelope(sim = DEVICE_SIM).copy(location_request = mapper.map(notification)))
            }
        }
    }

    public companion object {
        /** The capability that this collector supplies. */
        public val CAPABILITY: CapabilityId = CapabilityId("obs.loc.nfw")

        private val DEFAULT_PROBE_TIMEOUT: Duration = 5.seconds
        private const val DUPLICATE_WINDOW_NANOS: Long = 1_000_000_000L
        private const val DEVICE_SIM: Int = -1
    }
}
