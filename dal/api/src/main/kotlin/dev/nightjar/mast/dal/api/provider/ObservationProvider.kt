package dev.nightjar.mast.dal.api.provider

import dev.nightjar.mast.dal.api.capability.Availability
import dev.nightjar.mast.dal.api.capability.CapabilityId
import dev.nightjar.mast.dal.api.model.ObservationConfig
import dev.nightjar.mast.dal.api.model.ProbeContext
import dev.nightjar.mast.dal.api.model.ProviderHealth
import dev.nightjar.mast.dal.api.plugin.Plugin
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow
import nightjar.contract.v1.NormalizedEvent

/**
 * A backend that translates one family of data sources into normalized events.
 *
 * It serves the observation capabilities: cell, signalling, SIM, location, call and modem
 * events. Each backend is contributed through a Hilt `@IntoSet` binding of this interface.
 *
 * @since apiLevel 1
 */
public interface ObservationProvider : Plugin {
    /**
     * The stable name of the backend family, for example `aosp`. The name is a value for logs and
     * the capability report. No consumer branches on it.
     */
    public val backendId: String

    /**
     * Probes which observation capabilities this backend can supply on this device now.
     * The capability report and the onboarding checks use the result.
     */
    public suspend fun probe(ctx: ProbeContext): Map<CapabilityId, Availability>

    /**
     * Starts the event streams: applies the mask set, opens the sources and continues from the
     * sequence number in [config]. It serves every observation capability that the probe reports.
     */
    public suspend fun start(config: ObservationConfig)

    /** Stops the event streams and restores every log setting that [start] changed. */
    public suspend fun stop()

    /**
     * The normalized events of this backend. The flow is cold and emits nothing until [start].
     * Events from one source arrive in source order. All detectors read this stream.
     */
    public fun events(): Flow<NormalizedEvent>

    /** The health of the backend, for the pipeline health capability and the Health screen. */
    public val health: StateFlow<ProviderHealth>
}
