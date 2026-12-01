package dev.nightjar.mast.core.api.fakes.service

import dev.nightjar.mast.core.api.service.detection.CapabilityRegistry
import dev.nightjar.mast.core.api.service.detection.FeatureAvailability
import dev.nightjar.mast.core.api.service.detection.ProbeOutcome
import dev.nightjar.mast.core.api.service.detection.ProbeService
import dev.nightjar.mast.core.api.service.detection.RefusedPlugin
import dev.nightjar.mast.dal.api.capability.Availability
import dev.nightjar.mast.dal.api.capability.AvailabilityStatus
import dev.nightjar.mast.dal.api.capability.CapabilityId
import dev.nightjar.mast.dal.api.capability.CapabilityRequirement
import dev.nightjar.mast.dal.api.capability.InstallLevel
import dev.nightjar.mast.dal.api.capability.Tier
import dev.nightjar.mast.dal.api.model.DeviceProfileView
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext

/**
 * An in-memory [CapabilityRegistry] whose availabilities the test sets.
 *
 * [resolve] keeps the registry rules:
 * - Before the first [setAvailability] or [set] the result is [FeatureAvailability.Unknown].
 * - An ID without an availability blocks with status UNAVAILABLE and the reason
 *   [REASON_UNKNOWN_CAPABILITY]: unknown never reads as available.
 * - Each ID of [CapabilityRequirement.all] must be AVAILABLE or DEGRADED; the first one that is not
 *   (in ID order) blocks.
 * - When [CapabilityRequirement.any] is not empty, at least one of its IDs must be AVAILABLE or
 *   DEGRADED; else the first of them in ID order blocks.
 * - A DEGRADED capability that the feature uses is listed in [FeatureAvailability.Available.degraded].
 *
 * [refusedPlugins] keeps the newest [CapabilityRegistry.MAX_REFUSED_PLUGINS] entries.
 */
public class FakeCapabilityRegistry : CapabilityRegistry {
    private val lock = Any()
    private val availabilityFlow = MutableStateFlow<Map<CapabilityId, Availability>>(emptyMap())
    private val tierFlow = MutableStateFlow<Tier?>(null)
    private val levelsFlow = MutableStateFlow<Set<InstallLevel>>(emptySet())
    private val refusedFlow = MutableStateFlow<List<RefusedPlugin>>(emptyList())
    private val profileFlow = MutableStateFlow<DeviceProfileView?>(null)
    private var merged = false

    override val availability: StateFlow<Map<CapabilityId, Availability>> = availabilityFlow.asStateFlow()
    override val tier: StateFlow<Tier?> = tierFlow.asStateFlow()
    override val installLevels: StateFlow<Set<InstallLevel>> = levelsFlow.asStateFlow()
    override val refusedPlugins: StateFlow<List<RefusedPlugin>> = refusedFlow.asStateFlow()
    override val profile: StateFlow<DeviceProfileView?> = profileFlow.asStateFlow()

    /** Replaces every availability. It also ends the "not merged yet" state. */
    public fun setAvailability(all: Map<CapabilityId, Availability>) {
        synchronized(lock) {
            merged = true
            availabilityFlow.value = all.toMap()
        }
    }

    /** Sets the availability of one capability. It also ends the "not merged yet" state. */
    public fun set(id: CapabilityId, availability: Availability) {
        synchronized(lock) {
            merged = true
            availabilityFlow.value = availabilityFlow.value + (id to availability)
        }
    }

    /** Sets the tier. */
    public fun setTier(tier: Tier?) {
        tierFlow.value = tier
    }

    /** Sets the install levels. */
    public fun setInstallLevels(levels: Set<InstallLevel>) {
        levelsFlow.value = levels.toSet()
    }

    /** Sets the device profile. */
    public fun setProfile(profile: DeviceProfileView?) {
        profileFlow.value = profile
    }

    /** Adds a refused plug-in. The oldest entries leave when the list is full. */
    public fun refuse(plugin: RefusedPlugin) {
        synchronized(lock) {
            refusedFlow.value = (refusedFlow.value + plugin).takeLast(CapabilityRegistry.MAX_REFUSED_PLUGINS)
        }
    }

    override fun availabilityOf(id: CapabilityId): Availability? = availabilityFlow.value[id]

    override fun resolve(requirement: CapabilityRequirement): FeatureAvailability {
        val (isMerged, current) = synchronized(lock) { merged to availabilityFlow.value }
        if (!isMerged) return FeatureAvailability.Unknown
        val degraded = LinkedHashSet<CapabilityId>()
        for (id in requirement.all.sortedBy { it.value }) {
            val a = current[id] ?: return unknownCapability(id)
            if (!usable(a)) return blocked(id, a)
            if (a.status == AvailabilityStatus.DEGRADED) degraded += id
        }
        if (requirement.any.isNotEmpty()) {
            val ordered = requirement.any.sortedBy { it.value }
            val usableIds = ordered.filter { id -> current[id]?.let(::usable) == true }
            if (usableIds.isEmpty()) {
                val first = ordered.first()
                val a = current[first] ?: return unknownCapability(first)
                return blocked(first, a)
            }
            usableIds.filterTo(degraded) { current[it]?.status == AvailabilityStatus.DEGRADED }
        }
        return FeatureAvailability.Available(degraded)
    }

    private fun usable(a: Availability): Boolean =
        a.status == AvailabilityStatus.AVAILABLE || a.status == AvailabilityStatus.DEGRADED

    private fun blocked(id: CapabilityId, a: Availability) = FeatureAvailability.Unavailable(
        blockedBy = id,
        status = a.status,
        reasonKey = a.reasonKey.ifBlank { REASON_UNAVAILABLE },
        requiredLevel = a.requiredLevel,
    )

    private fun unknownCapability(id: CapabilityId) = FeatureAvailability.Unavailable(
        blockedBy = id,
        status = AvailabilityStatus.UNAVAILABLE,
        reasonKey = REASON_UNKNOWN_CAPABILITY,
        requiredLevel = null,
    )

    public companion object {
        /** The reason of a capability that the registry does not know. */
        public const val REASON_UNKNOWN_CAPABILITY: String = "unknown_capability"

        /** The reason when an unavailable capability has no reason key. */
        public const val REASON_UNAVAILABLE: String = "unavailable"
    }
}

/**
 * A [ProbeService] that runs [probe] for each probe.
 *
 * Only one probe runs at a time: a call while a probe runs waits for it and returns its outcome. The
 * probe runs to its end even when its caller is cancelled. A probe that throws gives no outcome:
 * the caller and every waiter get the exception, and [lastProbe] keeps the earlier outcome.
 */
public class FakeProbeService(private val probe: suspend () -> ProbeOutcome) : ProbeService {
    private val lock = Any()
    private val lastFlow = MutableStateFlow<ProbeOutcome?>(null)
    private var inFlight: CompletableDeferred<ProbeOutcome>? = null

    /** The number of probes that ran (joined calls do not count). */
    @Volatile public var runs: Int = 0
        private set

    override val lastProbe: StateFlow<ProbeOutcome?> = lastFlow.asStateFlow()

    override suspend fun runProbe(): ProbeOutcome {
        val (deferred, owner) = synchronized(lock) {
            val running = inFlight
            if (running != null) {
                running to false
            } else {
                val created = CompletableDeferred<ProbeOutcome>()
                inFlight = created
                runs += 1
                created to true
            }
        }
        if (!owner) return deferred.await()
        withContext(NonCancellable) {
            try {
                val outcome = probe()
                lastFlow.value = outcome
                deferred.complete(outcome)
            } catch (e: Throwable) {
                deferred.completeExceptionally(e)
            } finally {
                synchronized(lock) { inFlight = null }
            }
        }
        return deferred.await()
    }
}
