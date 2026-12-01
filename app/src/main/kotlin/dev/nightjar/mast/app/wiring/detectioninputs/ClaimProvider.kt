package dev.nightjar.mast.app.wiring.detectioninputs

import dev.nightjar.mast.dal.api.capability.Availability
import dev.nightjar.mast.dal.api.capability.AvailabilityConfidence
import dev.nightjar.mast.dal.api.capability.AvailabilityStatus
import dev.nightjar.mast.dal.api.capability.CapabilityCatalog
import dev.nightjar.mast.dal.api.capability.CapabilityId
import dev.nightjar.mast.dal.api.capability.CapabilityReasons
import dev.nightjar.mast.dal.api.model.ObservationConfig
import dev.nightjar.mast.dal.api.model.ProbeContext
import dev.nightjar.mast.dal.api.model.ProviderHealth
import dev.nightjar.mast.dal.api.plugin.CORE_API_LEVEL
import dev.nightjar.mast.dal.api.plugin.PluginMeta
import dev.nightjar.mast.dal.api.provider.ObservationProvider
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import nightjar.contract.v1.NormalizedEvent
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import kotlin.coroutines.cancellation.CancellationException

/**
 * One capability that a [ClaimProvider] claims, with the check that decides its availability now.
 * The check may suspend and may throw; a check that throws gives "not verified".
 */
class Claim(val id: CapabilityId, val check: suspend () -> Availability)

/**
 * An observation provider that claims capabilities from checks of app parts: the journal, the
 * store, the call-state publisher or the location sampler. The capability
 * registry then knows the inputs of the detectors that these parts serve.
 *
 * - Probe: runs every check. A check that throws gives "not verified", never "available", and the
 *   other checks still run.
 * - Events: [eventSource] when given, else none. The flow waits for [start] and never ends by itself,
 *   so the provider runner does not see a finished backend. A provider with no events serves its
 *   capabilities through events that other parts already publish on the bus (for example the
 *   enforcement events of the journal).
 * - Start and stop change nothing outside the provider: no modem or log setting is touched.
 */
class ClaimProvider(
    pluginId: String,
    override val backendId: String,
    private val claims: List<Claim>,
    private val eventSource: Flow<NormalizedEvent>? = null,
) : ObservationProvider {

    init {
        require(claims.map { it.id }.toSet().size == claims.size) { "Two claims name the same capability" }
    }

    private val running = MutableStateFlow(false)
    private val collecting = AtomicBoolean(false)
    private val delivered = AtomicLong(0L)
    private val mutableHealth = MutableStateFlow(ProviderHealth.STOPPED)

    @Volatile private var lastEventWallMs: Long? = null

    override val meta: PluginMeta = PluginMeta(
        id = pluginId,
        version = PLUGIN_VERSION,
        apiLevels = CORE_API_LEVEL..CORE_API_LEVEL,
        requires = emptySet(),
        provides = claims.mapTo(LinkedHashSet()) { it.id },
    )

    override val health: StateFlow<ProviderHealth> = mutableHealth.asStateFlow()

    override suspend fun probe(ctx: ProbeContext): Map<CapabilityId, Availability> {
        val out = LinkedHashMap<CapabilityId, Availability>()
        for (claim in claims) {
            out[claim.id] = try {
                claim.check()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                notVerified()
            } catch (e: LinkageError) {
                notVerified()
            }
        }
        return out
    }

    override suspend fun start(config: ObservationConfig) {
        running.value = true
        refreshHealth()
    }

    override suspend fun stop() {
        running.value = false
        refreshHealth()
    }

    override fun events(): Flow<NormalizedEvent> = flow {
        check(collecting.compareAndSet(false, true)) { "The events of $backendId are already collected" }
        try {
            running.first { it }
            val source = eventSource ?: awaitCancellation()
            source.collect { event ->
                delivered.incrementAndGet()
                lastEventWallMs = event.ts_wall_ms
                refreshHealth()
                emit(event)
            }
            // A source that ends has nothing more to send; the provider stays up.
            awaitCancellation()
        } finally {
            collecting.set(false)
        }
    }

    private fun refreshHealth() {
        mutableHealth.value = ProviderHealth(
            state = if (running.value) ProviderHealth.State.RUNNING else ProviderHealth.State.STOPPED,
            eventsDelivered = delivered.get(),
            lastEventWallMs = lastEventWallMs,
        )
    }

    companion object {
        private const val PLUGIN_VERSION: Int = 1
    }
}

/** The availability of [id] with [status], from a check that ran now. */
internal fun probed(id: CapabilityId, status: AvailabilityStatus): Availability = Availability(
    status = status,
    reasonKey = CapabilityCatalog.descriptionKeyFor(id),
    requiredLevel = null,
    confidence = AvailabilityConfidence.PROBED,
)

/** The availability of [id] with [status], from a fact that needs no check (bundled data, code). */
internal fun declared(id: CapabilityId, status: AvailabilityStatus): Availability = Availability(
    status = status,
    reasonKey = CapabilityCatalog.descriptionKeyFor(id),
    requiredLevel = null,
    confidence = AvailabilityConfidence.DECLARED,
)

/** A check that gave no answer. It never reads as available. */
internal fun notVerified(): Availability = Availability(
    status = AvailabilityStatus.UNVERIFIED,
    reasonKey = CapabilityReasons.UNVERIFIED,
    requiredLevel = null,
    confidence = AvailabilityConfidence.INFERRED,
)
