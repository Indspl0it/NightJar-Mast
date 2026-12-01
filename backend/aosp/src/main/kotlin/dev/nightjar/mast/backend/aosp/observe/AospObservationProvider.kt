package dev.nightjar.mast.backend.aosp.observe

import android.content.Context
import android.os.SystemClock
import android.telephony.euicc.EuiccManager
import dev.nightjar.mast.backend.aosp.carrier.AndroidCarrierConfigSource
import dev.nightjar.mast.backend.aosp.carrier.CarrierConfigBaselineStore
import dev.nightjar.mast.backend.aosp.carrier.CarrierConfigCollector
import dev.nightjar.mast.backend.aosp.inputs.AndroidFrameworkInputs
import dev.nightjar.mast.backend.aosp.inputs.FrameworkInputs
import dev.nightjar.mast.backend.aosp.nfw.AOSP_BACKEND
import dev.nightjar.mast.backend.aosp.nfw.EventStamper
import dev.nightjar.mast.backend.aosp.nfw.FrameworkNfwSource
import dev.nightjar.mast.backend.aosp.nfw.NfwCollector
import dev.nightjar.mast.backend.aosp.nfw.NfwMapper
import dev.nightjar.mast.backend.aosp.nfw.RequestorHasher
import dev.nightjar.mast.backend.aosp.sim.AospSimProvider
import dev.nightjar.mast.backend.aosp.sim.EsimProfileCollector
import dev.nightjar.mast.backend.aosp.sim.IccidHasher
import dev.nightjar.mast.backend.aosp.sim.SimChangeCollector
import dev.nightjar.mast.backend.aosp.sim.SimIdentityStore
import dev.nightjar.mast.backend.aosp.sim.SimInfoRootReader
import dev.nightjar.mast.backend.aosp.telephony.SelfInducedNetTypeWindow
import dev.nightjar.mast.backend.aosp.telephony.TelephonyCollector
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
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import nightjar.contract.v1.NormalizedEvent
import nightjar.contract.v1.Source
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import kotlin.coroutines.cancellation.CancellationException
import kotlin.time.Duration

/**
 * The observation provider of the Android framework (backend `aosp`, install level L1).
 *
 * It owns every hook-free framework collector: telephony (cell, signal, network type and
 * registration state), SIM changes, non-framework location, carrier config pushes and the
 * framework inputs of the detectors (radio power, call forwarding indicator, IMS registration,
 * throughput, received short messages).
 * All of them publish through the one flow of [events], so the pipeline reads one
 * stream for the whole backend.
 *
 * Probe: each collector probes its own capabilities, in parallel, within the probe timeout. A
 * collector that times out or fails gives "not verified" for each of its capabilities, never
 * "available". [provides] lists exactly the capabilities that the last probe found available.
 *
 * Start: the provider runs only the collectors that can supply data. A collector whose every
 * capability is unavailable or needs the LSPosed module (a probed fact) does not run. A collector
 * that needs a permission still runs, because the permission can come later. The AOSP backend
 * changes no modem log setting, so the mask set has no effect and [stop] has nothing to restore.
 *
 * Failures: a collector whose flow fails or ends stays failed until [restartSignal] emits (a
 * permission change, a subscription change, or another event that can fix the cause), and then it
 * starts again. A signal that arrives while the collector runs also starts it again at once if it
 * fails afterwards. There is no timer. A failure of one collector never stops the others.
 *
 * Sequence numbers: one counter per source, shared by the collectors of that source. A start with
 * a sequence number moves every counter to at least that number, so the sequence never goes back
 * after a restart. Framework sources keep no history, so no older event is sent again.
 *
 * The provider logs nothing, so no identifier can reach a log.
 */
public class AospObservationProvider internal constructor(
    private val streams: List<AospStream>,
    private val sequences: SourceSequences,
    private val wallMillis: () -> Long,
    private val restartSignal: Flow<Unit> = emptyFlow(),
) : ObservationProvider {

    init {
        require(streams.map { it.name }.toSet().size == streams.size) { "Two streams have the same name" }
        val all = streams.flatMap { it.capabilities }
        require(all.toSet().size == all.size) { "Two streams supply the same capability" }
    }

    /** The lifecycle state of one stream in a run. */
    private enum class Phase { WAITING, RUNNING, FAILED }

    /** One start of the provider. Identity matters: a new start is a new run. */
    private class Run(
        val config: ObservationConfig,
        val streams: List<AospStream>,
        val startWallMs: Long,
        val droppedAtStart: Long,
    ) {
        val phases = ConcurrentHashMap<String, Phase>()
        val conditions = ConcurrentHashMap<String, StreamCondition>()
        val lastWallMs = ConcurrentHashMap<String, Long>()

        /** Counts the restart signals of this run. A failed collector waits for it to change. */
        val signals = MutableStateFlow(0)

        /** Streams run on several threads when the collector uses a parallel dispatcher. */
        val delivered = AtomicLong(0L)

        @Volatile var lastEventWallMs: Long? = null
    }

    private val lifecycle = Mutex()
    private val healthLock = Any()
    private val runs = MutableStateFlow<Run?>(null)
    private val lastProbe = AtomicReference<Map<CapabilityId, Availability>?>(null)
    private val collecting = AtomicBoolean(false)
    private val mutableHealth = MutableStateFlow(ProviderHealth.STOPPED)

    override val backendId: String = AOSP_BACKEND

    override val meta: PluginMeta = PluginMeta(
        id = PLUGIN_ID,
        version = PLUGIN_VERSION,
        apiLevels = CORE_API_LEVEL..CORE_API_LEVEL,
        requires = emptySet(),
        provides = streams.flatMapTo(LinkedHashSet()) { it.capabilities },
    )

    override val health: StateFlow<ProviderHealth> = mutableHealth.asStateFlow()

    override suspend fun probe(ctx: ProbeContext): Map<CapabilityId, Availability> {
        val results = coroutineScope {
            streams.map { stream -> async { probeStream(stream, ctx.timeout) } }.awaitAll()
        }
        val merged = LinkedHashMap<CapabilityId, Availability>()
        for (result in results) merged.putAll(result)
        lastProbe.set(merged)
        return merged
    }

    /**
     * The capabilities that the last [probe] found available: exactly those of the collectors that
     * work on this device now. Empty before the first probe.
     */
    public fun provides(): Set<CapabilityId> =
        lastProbe.get()
            ?.filterValues { it.status == AvailabilityStatus.AVAILABLE }
            ?.keys
            .orEmpty()

    override suspend fun start(config: ObservationConfig) {
        lifecycle.withLock {
            val current = runs.value
            if (current != null && current.config == config) return
            val probed = lastProbe.get() ?: probe(ProbeContext(installLevel = InstallLevel.L1, sims = emptyList(), profile = null))
            val selected = streams.filter { wanted(it, config.streams) && runnable(it, probed) }
            config.fromSeq?.let(sequences::advanceTo)
            val run = Run(config, selected, wallMillis(), totalDropped())
            for (stream in selected) {
                run.phases[stream.name] = Phase.WAITING
                run.conditions[stream.name] = StreamCondition.OK
            }
            runs.value = run
            refreshHealth(run)
        }
    }

    override suspend fun stop() {
        lifecycle.withLock {
            synchronized(healthLock) {
                val run = runs.value
                runs.value = null
                mutableHealth.value = if (run == null) {
                    ProviderHealth.STOPPED
                } else {
                    ProviderHealth(
                        state = ProviderHealth.State.STOPPED,
                        eventsDelivered = run.delivered.get(),
                        eventsDropped = droppedSince(run),
                        lastEventWallMs = run.lastEventWallMs,
                    )
                }
            }
        }
    }

    /**
     * The events of every running collector. Cold: it emits nothing until [start], and [stop] closes
     * the collectors without ending the flow, so the next [start] continues it. A second collection
     * while one is active fails with [IllegalStateException], because each framework collector
     * allows one collection only.
     */
    @OptIn(ExperimentalCoroutinesApi::class)
    override fun events(): Flow<NormalizedEvent> = flow {
        check(collecting.compareAndSet(false, true)) { "The AOSP events are already collected" }
        try {
            emitAll(runs.flatMapLatest { run -> if (run == null) emptyFlow() else runEvents(run) })
        } finally {
            collecting.set(false)
            runs.value?.let { run ->
                for (stream in run.streams) run.phases[stream.name] = Phase.WAITING
                refreshHealth(run)
            }
        }
    }

    private fun runEvents(run: Run): Flow<NormalizedEvent> = channelFlow {
        refreshHealth(run)
        if (run.streams.isEmpty()) awaitCancellation()
        val sims = run.config.sims.mapTo(HashSet()) { it.index }
        launch { restartSignal.collect { run.signals.update { it + 1 } } }
        for (stream in run.streams) {
            launch {
                stream.condition.collect { condition ->
                    run.conditions[stream.name] = condition
                    refreshHealth(run)
                }
            }
            launch {
                runStream(run, stream) { event ->
                    if (sims.isEmpty() || event.sim == DEVICE_SIM || event.sim in sims) {
                        send(event)
                        run.delivered.incrementAndGet()
                        run.lastEventWallMs = event.ts_wall_ms
                        refreshHealth(run)
                    }
                }
            }
        }
    }

    private suspend fun runStream(run: Run, stream: AospStream, deliver: suspend (NormalizedEvent) -> Unit) {
        while (true) {
            run.phases[stream.name] = Phase.RUNNING
            refreshHealth(run)
            val signalsAtStart = run.signals.value
            val since = run.lastWallMs[stream.name] ?: run.startWallMs
            try {
                stream.events(since).collect { event ->
                    run.lastWallMs[stream.name] = event.ts_wall_ms
                    deliver(event)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                // The stream failed. The error text can hold framework data, so it is not kept.
            }
            run.phases[stream.name] = Phase.FAILED
            refreshHealth(run)
            // Wait for an event that can fix the cause. A signal seen during the run counts.
            run.signals.first { it != signalsAtStart }
        }
    }

    private suspend fun probeStream(stream: AospStream, timeout: Duration): Map<CapabilityId, Availability> {
        val reported = withTimeoutOrNull(timeout) {
            try {
                stream.probe()
            } catch (e: TimeoutCancellationException) {
                null
            } catch (e: CancellationException) {
                throw e
            } catch (e: RuntimeException) {
                null
            }
        }
        // Report every capability of the stream and nothing else: a missing answer is not verified.
        return stream.capabilities.associateWith { capability -> reported?.get(capability) ?: notVerified() }
    }

    private fun wanted(stream: AospStream, requested: Set<CapabilityId>): Boolean =
        requested.isEmpty() || stream.capabilities.any { it in requested }

    /** False only when the probe proved that no capability of the stream can work without a change. */
    private fun runnable(stream: AospStream, probed: Map<CapabilityId, Availability>): Boolean =
        stream.capabilities.any { probed[it]?.status !in NOT_RUNNABLE }

    private fun totalDropped(): Long = streams.sumOf { it.dropped }

    private fun droppedSince(run: Run): Long = (totalDropped() - run.droppedAtStart).coerceAtLeast(0L)

    private fun refreshHealth(run: Run) {
        synchronized(healthLock) {
            if (runs.value !== run) return
            mutableHealth.value = ProviderHealth(
                state = stateOf(run),
                eventsDelivered = run.delivered.get(),
                eventsDropped = droppedSince(run),
                lastEventWallMs = run.lastEventWallMs,
            )
        }
    }

    private fun stateOf(run: Run): ProviderHealth.State {
        if (run.streams.isEmpty()) return ProviderHealth.State.FAILED
        val states = run.streams.map { stream ->
            when (run.phases[stream.name] ?: Phase.WAITING) {
                Phase.WAITING -> ProviderHealth.State.STARTING
                Phase.FAILED -> ProviderHealth.State.FAILED
                Phase.RUNNING -> when (run.conditions[stream.name] ?: StreamCondition.OK) {
                    StreamCondition.OK -> ProviderHealth.State.RUNNING
                    StreamCondition.DEGRADED -> ProviderHealth.State.DEGRADED
                    StreamCondition.UNAVAILABLE -> ProviderHealth.State.FAILED
                }
            }
        }
        return when {
            states.all { it == ProviderHealth.State.FAILED } -> ProviderHealth.State.FAILED
            states.any { it == ProviderHealth.State.STARTING } -> ProviderHealth.State.STARTING
            states.all { it == ProviderHealth.State.RUNNING } -> ProviderHealth.State.RUNNING
            else -> ProviderHealth.State.DEGRADED
        }
    }

    public companion object {
        /** The plug-in id of this provider. */
        public const val PLUGIN_ID: String = "aosp_observation"

        private const val PLUGIN_VERSION: Int = 1
        private const val DEVICE_SIM: Int = -1

        private val NOT_RUNNABLE: Set<AvailabilityStatus> =
            setOf(AvailabilityStatus.UNAVAILABLE, AvailabilityStatus.NEEDS_INSTALL)

        /**
         * The provider with every framework collector of this backend.
         *
         * [carrierBaselines] keeps the carrier config baselines of the carrier config collector
         * between app runs. [iccidHasher] and [identityStore] serve the SIM-change collector, [requestorHasher] the
         * non-framework location collector. The app binds all three to the keyed identifier hash
         * and the store. [selfInduced] is the window that the allowed network types action records
         * into. [ioDispatcher] runs the blocking framework reads. [simInfoReader] is the root read
         * of the subscription table for the eSIM profile collector; without it that collector
         * publishes nothing and its capability stays degraded.
         */
        public fun create(
            context: Context,
            iccidHasher: IccidHasher,
            identityStore: SimIdentityStore,
            requestorHasher: RequestorHasher,
            selfInduced: SelfInducedNetTypeWindow,
            ioDispatcher: CoroutineDispatcher,
            carrierBaselines: CarrierConfigBaselineStore = CarrierConfigBaselineStore.NONE,
            simInfoReader: SimInfoRootReader? = null,
        ): AospObservationProvider {
            val app = context.applicationContext
            val sequences = SourceSequences(setOf(Source.SOURCE_FW, Source.SOURCE_NFW))
            val framework = EventStamper(Source.SOURCE_FW, sequences.counter(Source.SOURCE_FW))

            val telephony = TelephonyCollector.create(app, framework, selfInduced, ioDispatcher)
            val simSource = AospSimProvider.simStateSource(app, simInfoReader)
            val sim = SimChangeCollector(
                source = simSource,
                hasher = iccidHasher,
                identityStore = identityStore,
                readDispatcher = ioDispatcher,
                nextSeq = sequences.counter(Source.SOURCE_FW),
                elapsedRealtimeNanos = SystemClock::elapsedRealtimeNanos,
                wallClockMillis = System::currentTimeMillis,
            )
            val nfw = NfwCollector(
                FrameworkNfwSource(),
                NfwMapper(requestorHasher),
                EventStamper(Source.SOURCE_NFW, sequences.counter(Source.SOURCE_NFW)),
            )
            val carrierSource = AndroidCarrierConfigSource(app, ioDispatcher)
            val carrierConfig = CarrierConfigCollector(carrierSource, framework, carrierBaselines, ioDispatcher)
            val esim = EsimProfileCollector(
                reader = simInfoReader,
                hasher = iccidHasher,
                stamper = framework,
                triggers = { simSource.changes().map { } },
                ioDispatcher = ioDispatcher,
                euiccEnabled = { app.getSystemService(EuiccManager::class.java)?.isEnabled == true },
            )

            val streams = listOf(
                TelephonyStream(telephony, ioDispatcher),
                SimStream(sim, simSource, ioDispatcher),
                HookFreeStream("nfw", NfwCollector.CAPABILITY, { nfw.probe() }, { nfw.events() }),
                HookFreeStream(
                    "carrier_config",
                    CarrierConfigCollector.CAPABILITY,
                    { carrierConfig.probe() },
                    { carrierConfig.events() },
                    { carrierSource.dropped },
                ),
                HookFreeStream(
                    "esim",
                    FrameworkInputs.ESIM_PROFILES,
                    { withContext(ioDispatcher) { esim.probe() } },
                    { esim.events() },
                ),
            ) + AndroidFrameworkInputs(app, framework, ioDispatcher).streams()
            return AospObservationProvider(
                streams,
                sequences,
                System::currentTimeMillis,
                restartSignal = RestartSignals.of(app),
            )
        }
    }
}
