package dev.nightjar.mast.backend.iradio3.observe

import android.content.Context
import android.telephony.SubscriptionManager
import dev.nightjar.mast.backend.iradio3.probe.Hal3Capabilities
import dev.nightjar.mast.backend.iradio3.probe.Hal3Probe
import dev.nightjar.mast.backend.iradio3.probe.Hal3ProbeReport
import dev.nightjar.mast.backend.iradio3.probe.TelephonyHal3Surface
import dev.nightjar.mast.backend.iradio3.probe.hal3ControlAvailability
import dev.nightjar.mast.backend.iradio3.probe.hal3ObservationAvailability
import dev.nightjar.mast.dal.api.capability.Availability
import dev.nightjar.mast.dal.api.capability.AvailabilityStatus
import dev.nightjar.mast.dal.api.capability.CapabilityId
import dev.nightjar.mast.dal.api.capability.InstallLevel
import dev.nightjar.mast.dal.api.model.ObservationConfig
import dev.nightjar.mast.dal.api.model.ProbeContext
import dev.nightjar.mast.dal.api.model.ProviderHealth
import dev.nightjar.mast.dal.api.plugin.CORE_API_LEVEL
import dev.nightjar.mast.dal.api.plugin.PluginMeta
import dev.nightjar.mast.dal.api.provider.ObservationProvider
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import nightjar.contract.v1.Confidence
import nightjar.contract.v1.NormalizedEvent
import nightjar.contract.v1.Source
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import kotlin.coroutines.cancellation.CancellationException
import kotlin.time.Duration

/**
 * The observation provider of the Android radio interface 3.0 (backend `iradio3`, tier T4).
 *
 * It publishes the transparency reports of the modem: a security algorithm update gives a
 * `SecurityModeObserved` event and an identifier disclosure gives an `IdentityRequested` event,
 * both with source HAL3 and confidence MEDIUM.
 *
 * Probe: [Hal3Probe] records each security API as works, returns disabled or throws, without a
 * modem request. [report] keeps the last record for the Health screen. A capability is available
 * only when its reports are on and the event source can deliver them. A modem that refused the
 * feature at boot gives "unavailable" with the OEM reason, and then the provider emits no
 * event.
 *
 * Start: the event source runs only when a capability can work. A source flow that fails or ends
 * leaves the provider degraded until [restartSignal] emits (the source reports a change that can
 * fix the cause, for example the link to the bridge or the hook comes back), and then it starts
 * again. A signal during the run counts. There is no timer. Sequence numbers are monotonic: a start with a sequence number moves the counter to at
 * least that number.
 *
 * The provider logs nothing, and reports carry no PLMN and no identifier value.
 */
public class Hal3ObservationProvider internal constructor(
    private val probeRunner: suspend () -> Hal3ProbeReport,
    private val source: Hal3EventSource,
    private val slotOfSubscription: (Int) -> Int?,
    private val restartSignal: Flow<Unit> = source.restartSignal(),
) : ObservationProvider {

    /** One start. Identity matters: a new start is a new run. */
    private class Run(val config: ObservationConfig, val runnable: Boolean)

    private val lifecycle = Mutex()
    private val healthLock = Any()
    private val runs = MutableStateFlow<Run?>(null)
    private val collecting = AtomicBoolean(false)
    private val lastAvailability = AtomicReference<Map<CapabilityId, Availability>?>(null)
    private val mutableReport = MutableStateFlow<Hal3ProbeReport?>(null)
    private val mutableHealth = MutableStateFlow(ProviderHealth.STOPPED)
    private val sequence = AtomicLong(0L)
    private val delivered = AtomicLong(0L)
    private val unmapped = AtomicLong(0L)

    @Volatile private var lastEventWallMs: Long? = null

    override val backendId: String = BACKEND_ID

    override val meta: PluginMeta = PluginMeta(
        id = PLUGIN_ID,
        version = PLUGIN_VERSION,
        apiLevels = CORE_API_LEVEL..CORE_API_LEVEL,
        requires = emptySet(),
        provides = Hal3Capabilities.OBSERVATION.keys,
    )

    override val health: StateFlow<ProviderHealth> = mutableHealth.asStateFlow()

    /** The last probe record, with the result of every security API. Null before the first probe. */
    public val report: StateFlow<Hal3ProbeReport?> = mutableReport.asStateFlow()

    /** The number of reports that the contract cannot express (IMS connections, unknown values). */
    public val unmappedReports: Long
        get() = unmapped.get()

    override suspend fun probe(ctx: ProbeContext): Map<CapabilityId, Availability> {
        val probeReport = bounded(ctx.timeout) { probeRunner() }
        val route = bounded(ctx.timeout) { source.canDeliver() }
        mutableReport.value = probeReport
        val result = hal3ObservationAvailability(probeReport, route)
        lastAvailability.set(result)
        return result
    }

    /** The capabilities that the last [probe] found available. Empty before the first probe. */
    public fun provides(): Set<CapabilityId> =
        lastAvailability.get()
            ?.filterValues { it.status == AvailabilityStatus.AVAILABLE }
            ?.keys
            .orEmpty()

    /** The availability of the controls from the last probe record, for the radio-policy action. */
    public fun controlAvailability(): Map<CapabilityId, Availability> = hal3ControlAvailability(mutableReport.value)

    override suspend fun start(config: ObservationConfig) {
        lifecycle.withLock {
            val current = runs.value
            if (current != null && current.config == config) return
            if (config.streams.isNotEmpty() && config.streams.none { it in Hal3Capabilities.OBSERVATION }) {
                // None of the requested streams comes from this backend.
                synchronized(healthLock) {
                    runs.value = null
                    mutableHealth.value = ProviderHealth.STOPPED
                }
                return
            }
            val probed = lastAvailability.get()
                ?: probe(ProbeContext(installLevel = InstallLevel.L1, sims = emptyList(), profile = null))
            val canWork = probed.values.any { it.status !in NOT_RUNNABLE }
            config.fromSeq?.let(::advanceTo)
            delivered.set(0L)
            lastEventWallMs = null
            val run = Run(config, runnable = canWork)
            runs.value = run
            setHealth(run, if (run.runnable) ProviderHealth.State.STARTING else ProviderHealth.State.FAILED, probed)
        }
    }

    override suspend fun stop() {
        lifecycle.withLock {
            synchronized(healthLock) {
                val wasRunning = runs.value != null
                runs.value = null
                mutableHealth.value = if (wasRunning) {
                    ProviderHealth(
                        state = ProviderHealth.State.STOPPED,
                        eventsDelivered = delivered.get(),
                        lastEventWallMs = lastEventWallMs,
                    )
                } else {
                    ProviderHealth.STOPPED
                }
            }
        }
    }

    /**
     * The events. Cold: nothing before [start], and nothing while no capability can work. [stop]
     * closes the event source without ending the flow. A second collection while one is active
     * fails with [IllegalStateException].
     */
    @OptIn(ExperimentalCoroutinesApi::class)
    override fun events(): Flow<NormalizedEvent> = flow {
        check(collecting.compareAndSet(false, true)) { "The radio interface events are already collected" }
        try {
            emitAll(runs.flatMapLatest { run -> if (run == null || !run.runnable) emptyFlow() else runEvents(run) })
        } finally {
            collecting.set(false)
        }
    }

    private fun runEvents(run: Run): Flow<NormalizedEvent> = flow {
        val sims = run.config.sims.mapTo(HashSet()) { it.index }
        val signals = MutableStateFlow(0)
        coroutineScope {
            launch { restartSignal.collect { signals.update { it + 1 } } }
            while (true) {
                setHealth(run, ProviderHealth.State.RUNNING, null)
                val signalsAtStart = signals.value
                try {
                    source.reports().collect { report ->
                        val event = toEvent(report)
                        if (event == null) {
                            unmapped.incrementAndGet()
                        } else if (sims.isEmpty() || event.sim == DEVICE_SIM || event.sim in sims) {
                            emit(event)
                            delivered.incrementAndGet()
                            lastEventWallMs = event.ts_wall_ms
                            setHealth(run, ProviderHealth.State.RUNNING, null)
                        }
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    // The source failed. The error text can hold framework data, so it is not kept.
                }
                setHealth(run, ProviderHealth.State.DEGRADED, null)
                signals.first { it != signalsAtStart }
            }
        }
    }

    private fun toEvent(report: Hal3Report): NormalizedEvent? {
        val sim = report.subscriptionId?.let(slotOfSubscription)?.takeIf { it >= 0 } ?: DEVICE_SIM
        val envelope = NormalizedEvent(
            seq = nextSeq(),
            ts_elapsed_ns = report.elapsedNanos.coerceAtLeast(0L),
            sim = sim,
            source = Source.SOURCE_HAL3,
            confidence = Confidence.CONFIDENCE_MEDIUM,
            backend = BACKEND_ID,
            ts_wall_ms = report.wallMs,
            schema_minor = SCHEMA_MINOR,
        )
        return when (report) {
            is SecurityAlgorithmReport -> Hal3EventMapper.securityMode(report)?.let { envelope.copy(security_mode_observed = it) }
            is IdentifierDisclosureReport -> envelope.copy(identity_requested = Hal3EventMapper.identityRequest(report))
        }
    }

    /** The next sequence number. It stops at the largest unsigned value and never wraps. */
    private fun nextSeq(): Long = sequence.updateAndGet { if (it == UNSIGNED_MAX) it else it + 1 }

    private fun advanceTo(first: Long) {
        if (first == 0L) return
        val floor = first - 1
        sequence.updateAndGet { if (java.lang.Long.compareUnsigned(it, floor) < 0) floor else it }
    }

    private fun setHealth(run: Run, state: ProviderHealth.State, probed: Map<CapabilityId, Availability>?) {
        synchronized(healthLock) {
            if (runs.value !== run) return
            val reason = if (state == ProviderHealth.State.FAILED && probed != null) {
                probed.values.firstOrNull { it.status != AvailabilityStatus.AVAILABLE }?.reasonKey
            } else {
                null
            }
            mutableHealth.value = ProviderHealth(
                state = state,
                eventsDelivered = delivered.get(),
                lastEventWallMs = lastEventWallMs,
                reasonKey = reason,
            )
        }
    }

    /** Runs [block] within [timeout]. A timeout or an error gives null: the step proved nothing. */
    private suspend fun <T> bounded(timeout: Duration, block: suspend () -> T): T? = withTimeoutOrNull(timeout) {
        try {
            block()
        } catch (e: TimeoutCancellationException) {
            null
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            null
        }
    }

    public companion object {
        /** The backend name in each event of this backend. */
        public const val BACKEND_ID: String = "iradio3"

        /** The plug-in id of this provider. */
        public const val PLUGIN_ID: String = "iradio3_observation"

        private const val PLUGIN_VERSION: Int = 1
        private const val SCHEMA_MINOR: Int = 1
        private const val DEVICE_SIM: Int = -1
        private const val UNSIGNED_MAX: Long = -1L

        private val NOT_RUNNABLE: Set<AvailabilityStatus> =
            setOf(AvailabilityStatus.UNAVAILABLE, AvailabilityStatus.NEEDS_INSTALL)

        /**
         * The provider for the app. [source] delivers the reports: [NoRouteHal3EventSource] unless
         * a route exists. [ioDispatcher] runs the blocking framework calls of the probe.
         */
        public fun create(
            context: Context,
            source: Hal3EventSource,
            ioDispatcher: CoroutineDispatcher,
        ): Hal3ObservationProvider {
            val probe = Hal3Probe(TelephonyHal3Surface(context), ioDispatcher)
            return Hal3ObservationProvider(
                probeRunner = probe::run,
                source = source,
                slotOfSubscription = { id -> if (id < 0) null else SubscriptionManager.getSlotIndex(id).takeIf { it >= 0 } },
            )
        }
    }
}
