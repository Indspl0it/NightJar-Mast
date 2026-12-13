package dev.nightjar.mast.app.wiring.oem

import dev.nightjar.mast.app.wiring.resume.ResumeSignal
import dev.nightjar.mast.core.api.event.EventBus
import dev.nightjar.mast.dal.api.capability.InstallLevel
import dev.nightjar.mast.dal.api.model.DeviceProfileView
import dev.nightjar.mast.dal.api.model.ProbeContext
import dev.nightjar.mast.dal.api.provider.OemExtension
import dev.nightjar.mast.dal.api.provider.extra.HookState
import dev.nightjar.mast.dal.registry.capability.CapabilityRegistry
import dev.nightjar.mast.dal.registry.capability.ProviderKind
import dev.nightjar.mast.dal.registry.capability.probeProvider
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import nightjar.contract.v1.PipelineHealth
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/**
 * Runs the OEM extensions: it activates them for the matched device profile, probes them into the
 * capability registry and gives their events to the event bus.
 *
 * - Activation: at start, each extension gets `matches` with the view of the matched profile. An
 *   extension for another OEM stays inactive. Without a matched profile no extension activates.
 * - Probes: at start, at each change of the hook state or of the state of one hook (a hooked
 *   process linked or a hook became unresolved), and at each [resume] event (the app comes
 *   to the foreground, the phone unlocks, the bridge session comes up). No timer probes. The probe gets
 *   the profile view and install level 3 while the LSPosed hook is active or degraded, else level 1.
 *   A probe that fails or takes too long marks the capabilities of that extension as failed or not
 *   confirmed; other providers are not affected.
 * - Events: one collector per extension publishes its events on [bus]. A collector that fails
 *   waits for the next [resume] event and then starts again. No timer starts it. A flow that ends
 *   normally is not started again.
 * - Key-log events reach the bus once, through the hook provider with the key-log translation. An
 *   extension does not put them in its own stream (the OPLUS extension sends only hook health
 *   events), so the runner passes every extension event as it is.
 *
 * The runner never writes to the modem and starts no action.
 */
class OemExtensionRunner(
    private val extensions: List<OemExtension>,
    private val registry: CapabilityRegistry,
    private val bus: EventBus,
    private val profile: () -> DeviceProfileView?,
    private val hookState: Flow<HookState>,
    private val scope: CoroutineScope,
    private val log: (String, Throwable?) -> Unit = { _, _ -> },
    private val resume: ResumeSignal,
    private val probeTimeout: Duration = DEFAULT_PROBE_TIMEOUT,
    /**
     * The health of each hook by hook id. A hooked process that links after the phone process (the
     * OEM radio service, for example) adds its hooks here while the hook state stays the same, and
     * the capabilities that its hooks serve change with it. So a change of a hook's state or detail
     * probes again.
     */
    private val hookStatuses: Flow<Map<String, PipelineHealth>> = NO_STATUSES,
) {
    init {
        require(probeTimeout.isPositive()) { "The probe timeout must be positive: $probeTimeout" }
    }

    private val started = AtomicBoolean(false)
    private val published = AtomicLong(0)

    /** How many events the runner gave to the bus. */
    val eventsPublished: Long get() = published.get()

    /** Starts the runner. Returns false when it was already started. Call it off the main thread. */
    fun start(): Boolean {
        if (!started.compareAndSet(false, true)) return false
        val view = try {
            profile()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            log("The device profile could not be read.", e)
            null
        }
        if (view != null) {
            for (extension in extensions) activate(extension, view)
        }
        for (extension in extensions) scope.launch { pump(extension) }
        scope.launch {
            combine(
                hookState.map { levelFor(it) }.distinctUntilChanged(),
                hookStatuses.map { fitOf(it) }.distinctUntilChanged(),
                resume.generation,
            ) { level, _, _ -> level }
                .collectLatest { level -> probeAll(view, level) }
        }
        return true
    }

    private fun activate(extension: OemExtension, view: DeviceProfileView) {
        val matched = try {
            extension.matches(view)
        } catch (e: Exception) {
            log("OEM extension ${extension.meta.id} failed to match.", e)
            false
        } catch (e: LinkageError) {
            log("OEM extension ${extension.meta.id} cannot run on this phone.", e)
            false
        }
        if (matched) log("OEM extension ${extension.meta.id} is active for profile ${view.profileId}.", null)
    }

    private suspend fun probeAll(view: DeviceProfileView?, level: InstallLevel) {
        val ctx = ProbeContext(installLevel = level, sims = emptyList(), profile = view, timeout = probeTimeout)
        for (extension in extensions) {
            val input = probeProvider(
                meta = extension.meta,
                kind = ProviderKind.OEM_EXTENSION,
                timeout = probeTimeout + PROBE_MARGIN,
            ) { extension.probe(ctx) }
            try {
                registry.putProvider(input)
            } catch (e: RuntimeException) {
                log("The registry refused the probe of ${extension.meta.id}.", e)
            }
        }
    }

    private suspend fun pump(extension: OemExtension) {
        while (true) {
            val generation = resume.generation.value
            val failed = try {
                extension.events().collect { event ->
                    bus.publish(listOf(event))
                    published.incrementAndGet()
                }
                false
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                log("The events of OEM extension ${extension.meta.id} failed.", e)
                true
            } catch (e: LinkageError) {
                log("The events of OEM extension ${extension.meta.id} cannot run on this phone.", e)
                return
            }
            if (!failed) return
            // Wait for the next event that can change the outcome. No timer.
            resume.awaitAfter(generation)
        }
    }

    companion object {
        val DEFAULT_PROBE_TIMEOUT: Duration = 10.seconds
        private val PROBE_MARGIN: Duration = 2.seconds

        /** Level 3 while the LSPosed hook runs (also degraded), else level 1. */
        fun levelFor(state: HookState): InstallLevel = when (state) {
            HookState.ACTIVE, HookState.DEGRADED -> InstallLevel.L3
            HookState.ABSENT, HookState.LOADING -> InstallLevel.L1
        }

        /** The hook state flow when the app has no hook channel: absent. */
        val NO_HOOK: Flow<HookState> = flowOf(HookState.ABSENT)

        /** The hook statuses when the app has no hook channel: none. */
        val NO_STATUSES: Flow<Map<String, PipelineHealth>> = flowOf(emptyMap())

        /**
         * The part of the hook statuses that a probe reads: the state and the detail of each hook.
         * A change of another field (a time stamp) does not probe again.
         */
        internal fun fitOf(statuses: Map<String, PipelineHealth>): Map<String, Pair<PipelineHealth.State, String>> =
            statuses.mapValues { (_, health) -> health.state to health.detail_code }
    }
}
