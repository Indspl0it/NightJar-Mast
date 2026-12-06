package dev.nightjar.mast.app.wiring.bringup

import dev.nightjar.mast.backend.bridgeclient.health.BridgeAvailability
import dev.nightjar.mast.backend.bridgeclient.health.BridgeAvailabilityState
import dev.nightjar.mast.backend.bridgeclient.health.RootCheck
import dev.nightjar.mast.app.wiring.resume.ResumeSignal
import dev.nightjar.mast.core.api.event.EventBus
import dev.nightjar.mast.core.api.event.EventType
import dev.nightjar.mast.dal.api.capability.AvailabilityStatus
import dev.nightjar.mast.dal.api.capability.CapabilityId
import dev.nightjar.mast.dal.api.capability.InstallLevel
import dev.nightjar.mast.dal.api.model.MaskSet
import dev.nightjar.mast.dal.api.model.ObservationConfig
import dev.nightjar.mast.dal.api.model.ProbeContext
import dev.nightjar.mast.dal.api.provider.ObservationProvider
import dev.nightjar.mast.dal.registry.capability.CapabilityRegistry
import dev.nightjar.mast.dal.registry.capability.InstallState
import dev.nightjar.mast.dal.registry.capability.ProviderInput
import dev.nightjar.mast.dal.registry.capability.ProviderKind
import dev.nightjar.mast.dal.registry.capability.probeProvider
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds
import nightjar.contract.v1.NormalizedEvent

/**
 * Runs the observation backends: it probes them into the capability registry, starts them and
 * gives their events to the event bus. Without it no backend runs, every capability stays unknown
 * and no detector, recorder or screen gets data.
 *
 * - Events: one collector per backend, for the life of the process, publishes each event on
 *   [bus]. A collector that fails waits for the next event that can change the outcome: a
 *   [resume] event (app in the foreground, phone unlocked, bridge session up) or a new start of
 *   that backend. No timer starts it again. A flow that ends normally is not started again: the
 *   backend has nothing more to send.
 * - Probes: at start, at each change of the bridge state or the root check, at each [resume]
 *   event (a granted permission, a new package, an unlock), and when a backend sends its first
 *   event of a type since the bridge state last changed. A backend proves a capability only with
 *   its first events or decoder counters, which arrive some time after the bridge is up, so a
 *   probe at that moment proves nothing; the first event of each type is the proof, so it triggers
 *   the next probe. Triggers that come while a round runs merge into one more round after it; a
 *   bridge state change cancels the probes of a round, never a backend start that runs. There is
 *   no probe timer. Each result replaces the claims
 *   of that backend in the registry. A probe
 *   that fails or takes too long marks the backend's capabilities as failed or not confirmed (see
 *   [probeProvider]); the other backends are not affected.
 * - Install level: root granted gives [InstallLevel.L1]. Any other root check gives no level, which
 *   the merge shows as "not verified", never as available.
 * - Start: a backend starts after its first probe. When a later probe finds more available
 *   capabilities than at its last start (for example after the bridge came up or the user granted a
 *   permission), the backend is stopped and started again so it streams them too. A start or stop
 *   that throws is logged and the backend is tried again at the next probe (the next event above).
 *
 * The runner never writes to the modem. A backend start applies only its log masks, which the
 * bridge restores when it stops.
 */
class ProviderRunner(
    private val providers: List<ObservationProvider>,
    private val registry: CapabilityRegistry,
    private val bus: EventBus,
    private val availability: StateFlow<BridgeAvailability>,
    private val scope: CoroutineScope,
    private val log: RunnerLog = RunnerLog.NONE,
    private val install: Flow<InstallFacts> = flowOf(InstallFacts.NONE),
    private val resume: ResumeSignal,
    private val probeTimeout: Duration = DEFAULT_PROBE_TIMEOUT,
    private val probeTriggers: Flow<Any> = emptyFlow(),
) {
    init {
        require(probeTimeout.isPositive()) { "The probe timeout must be positive: $probeTimeout" }
    }

    /** Counts the first events of a type that a backend sent since the bridge state last changed. */
    private val evidence = MutableStateFlow(0L)

    /** For each backend ID: the event types it sent since the bridge state last changed. */
    private val seenTypes = ConcurrentHashMap<String, MutableSet<EventType>>()

    /** For each backend ID: how often the runner started it. A failed collector waits for a new start. */
    private val startCounts = ConcurrentHashMap<String, MutableStateFlow<Long>>()

    private fun startCount(id: String): MutableStateFlow<Long> = startCounts.getOrPut(id) { MutableStateFlow(0L) }

    /** For each backend ID: the usable capabilities in the last logged line. */
    private val loggedUsable = ConcurrentHashMap<String, List<String>>()

    private val started = AtomicBoolean(false)
    private val lifecycle = Mutex()

    /** For each backend ID: the available capabilities at its last good start. Guarded by [lifecycle]. */
    private val startedWith = HashMap<String, Set<CapabilityId>>()

    private val published = AtomicLong(0)

    /** How many events the runner gave to the bus. */
    val eventsPublished: Long get() = published.get()

    /** Starts the runner. Returns false when it was already started. */
    fun start(): Boolean {
        if (!started.compareAndSet(false, true)) return false
        for (provider in providers) scope.launch { pump(provider) }
        scope.launch {
            // A change that a probe reads without an event (a hook that installed in a process) asks
            // for the next probe, as the first event of a type does.
            probeTriggers.collect { evidence.update { it + 1L } }
        }
        scope.launch {
            // One line per change, so a bridge that stays down shows why.
            availability
                .map { Triple(it.state, it.rootCheck, it.reason) }
                .distinctUntilChanged()
                .collect { (state, root, reason) -> log.info("Bridge $state, root $root, reason ${reason ?: "none"}.") }
        }
        scope.launch {
            // The install level follows the root check, the boot module and the hook link.
            combine(availability.map { it.rootCheck }.distinctUntilChanged(), install.distinctUntilChanged()) { root, facts ->
                installStateFor(root, facts)
            }
                .distinctUntilChanged()
                .collect { state ->
                    registry.setInstallState(state)
                    log.info("Install level ${state.level ?: "unknown"}, hook loaded ${state.hookLoaded}.")
                }
        }
        scope.launch {
            // A new bridge state or root check starts the proof by events again. It cancels a probe
            // round of the old state; a backend start that runs is never cancelled (see probeAndStart).
            val bridge = availability
                .map { it.state to it.rootCheck }
                .distinctUntilChanged()
                .onEach { seenTypes.clear() }
            bridge.collectLatest { (state, _) ->
                // Resume and first-event triggers that come during a round merge into one more
                // round after it, so a start-up burst of new event types gives about one round.
                combine(resume.generation, evidence) { _, _ -> Unit }
                    .conflate()
                    .collect { probeAndStart(state) }
            }
        }
        return true
    }

    private suspend fun pump(provider: ObservationProvider) {
        val id = provider.meta.id
        while (true) {
            val generation = resume.generation.value
            val starts = startCount(id).value
            val failed = try {
                provider.events().collect { event ->
                    bus.publish(listOf(event))
                    published.incrementAndGet()
                    noteEvidence(id, event)
                }
                false
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                log.warn("The events of backend ${provider.backendId} failed.", e)
                true
            } catch (e: LinkageError) {
                log.warn("The events of backend ${provider.backendId} cannot run on this phone.", e)
                return
            }
            if (!failed) return
            // Wait for the next event that can change the outcome: a resume event or a new start.
            combine(resume.generation, startCount(id)) { g, s -> g > generation || s > starts }.first { it }
        }
    }

    /** The first event of a type from a backend is proof for its capabilities: it asks for a probe. */
    private fun noteEvidence(backendId: String, event: NormalizedEvent) {
        val type = EventType.of(event) ?: return
        val seen = seenTypes.getOrPut(backendId) { ConcurrentHashMap.newKeySet() }
        if (seen.add(type)) evidence.update { it + 1L }
    }

    private suspend fun probeAndStart(state: BridgeAvailabilityState) {
        val ctx = ProbeContext(installLevel = InstallLevel.L1, sims = emptyList(), profile = null, timeout = probeTimeout)
        val inputs: List<Pair<ObservationProvider, ProviderInput>> = coroutineScope {
            providers.map { provider ->
                async {
                    provider to probeProvider(
                        meta = provider.meta,
                        kind = ProviderKind.BACKEND,
                        timeout = probeTimeout + PROBE_MARGIN,
                    ) { provider.probe(ctx) }
                }
            }.awaitAll()
        }
        for ((_, input) in inputs) {
            try {
                registry.putProvider(input)
            } catch (e: RuntimeException) {
                log.warn("The registry refused the probe of ${input.meta.id}.", e)
            }
        }
        log.info("Probed ${inputs.size} backends, bridge state $state.")
        // One line when the capabilities of a backend change, so a missing capability shows which backend lacked it.
        for ((provider, input) in inputs) {
            val ids = usable(input).map { it.value }.sorted()
            if (loggedUsable.put(provider.meta.id, ids) != ids) {
                log.info("Backend ${provider.backendId} (${provider.meta.id}) usable: ${ids.joinToString(",")}.")
            }
        }
        // Not cancellable: a start cancelled half way left the backend started but not recorded,
        // and the next round started it again with no stop (duplicate subscriptions).
        withContext(NonCancellable) {
            lifecycle.withLock {
                for ((provider, input) in inputs) startIfNeeded(provider, usable(input))
            }
        }
    }

    private suspend fun startIfNeeded(provider: ObservationProvider, usable: Set<CapabilityId>) {
        val id = provider.meta.id
        val before = startedWith[id]
        if (before != null && before.containsAll(usable)) return
        try {
            if (before != null) provider.stop()
            provider.start(CONFIG)
            startCount(id).update { it + 1L }
            startedWith[id] = usable
            log.info("Started backend ${provider.backendId} with ${usable.size} usable capabilities.")
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            startedWith.remove(id)
            log.warn("Backend ${provider.backendId} did not start.", e)
        } catch (e: LinkageError) {
            startedWith.remove(id)
            log.warn("Backend ${provider.backendId} cannot run on this phone.", e)
        }
    }

    /** Logs of the runner. The app passes Android log calls. */
    interface RunnerLog {
        fun info(message: String)

        fun warn(message: String, error: Throwable?)

        companion object {
            val NONE: RunnerLog = object : RunnerLog {
                override fun info(message: String) = Unit

                override fun warn(message: String, error: Throwable?) = Unit
            }
        }
    }

    companion object {
        val DEFAULT_PROBE_TIMEOUT: Duration = 10.seconds
        private val PROBE_MARGIN: Duration = 2.seconds

        /** Continuous detection on every available stream and SIM, from the saved resume point. */
        val CONFIG: ObservationConfig = ObservationConfig(maskSet = MaskSet.BASELINE)

        /* Root granted: level 1 (root and the bridge). Else unknown, which never reads as usable. */
        /**
         * The install state: no level without root, L1 with root, L2 when the boot module is also
         * active, L3 when the phone-process hook is also loaded. [InstallState.hookLoaded] follows
         * the hook alone, so a hook without the boot module still counts as loaded.
         */
        fun installStateFor(root: RootCheck?, facts: InstallFacts = InstallFacts.NONE): InstallState {
            val level = when {
                root != RootCheck.GRANTED -> null
                facts.moduleActive && facts.hookLoaded -> InstallLevel.L3
                facts.moduleActive -> InstallLevel.L2
                else -> InstallLevel.L1
            }
            return InstallState(level = level, hookLoaded = facts.hookLoaded)
        }

        /** The capabilities that a probe input claims as available or degraded. */
        fun usable(input: ProviderInput): Set<CapabilityId> = input.claims
            .filterValues { it.status == AvailabilityStatus.AVAILABLE || it.status == AvailabilityStatus.DEGRADED }
            .keys
    }
}

/**
 * What is installed next to the app: [moduleActive] when the boot module is active (present, not
 * turned off, not marked for removal), [hookLoaded] when the phone-process hook is linked now.
 */
data class InstallFacts(val moduleActive: Boolean, val hookLoaded: Boolean) {
    companion object {
        /** Nothing found. */
        val NONE: InstallFacts = InstallFacts(moduleActive = false, hookLoaded = false)
    }
}
