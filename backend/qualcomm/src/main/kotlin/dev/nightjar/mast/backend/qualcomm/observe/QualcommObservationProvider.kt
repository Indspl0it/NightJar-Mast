package dev.nightjar.mast.backend.qualcomm.observe

import dev.nightjar.mast.backend.bridgeclient.ipc.BridgeClient
import dev.nightjar.mast.backend.bridgeclient.ipc.BridgeClientStats
import dev.nightjar.mast.backend.bridgeclient.ipc.BridgeHealth
import dev.nightjar.mast.backend.bridgeclient.ipc.BridgeReasons
import dev.nightjar.mast.backend.bridgeclient.ipc.BridgeState
import dev.nightjar.mast.dal.api.capability.Availability
import dev.nightjar.mast.dal.api.capability.AvailabilityStatus
import dev.nightjar.mast.dal.api.capability.CapabilityId
import dev.nightjar.mast.dal.api.capability.CapabilityReasons
import dev.nightjar.mast.dal.api.model.MaskSet
import dev.nightjar.mast.dal.api.model.ObservationConfig
import dev.nightjar.mast.dal.api.model.ProbeContext
import dev.nightjar.mast.dal.api.model.ProviderHealth
import dev.nightjar.mast.dal.api.plugin.CORE_API_LEVEL
import dev.nightjar.mast.dal.api.plugin.PluginMeta
import dev.nightjar.mast.dal.api.provider.ObservationProvider
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import nightjar.contract.v1.DecoderStats
import nightjar.contract.v1.NormalizedEvent
import nightjar.contract.v1.Source
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

/**
 * The observation provider of the Qualcomm backend: it forwards the normalized events that the
 * root bridge decodes (mapped modem debug strings, metadata of encrypted log packets, plaintext
 * log packets on tier T2, QMI indications) and the client's gap markers.
 *
 * The bridge does all vendor decoding. This provider changes no event: each bridge event gives
 * exactly one published event, in bridge order. The bus keeps the order per SIM. One exception:
 * the first SIM settings read of a phone proves the capability that the analyzers of it wait for,
 * so they miss it. The provider sends the kept reads once more, unchanged, at the first event
 * after a probe reports that capability.
 *
 * Probe: from the bridge status (log transport open, decoder counters, modem state, API level
 * refusal) and the sources of the events seen. [provides] lists exactly the capabilities that the
 * last probe proved available. See [qualcommAvailability].
 *
 * Detailed capabilities (NAS, RRC, paging, system information, modem state and the others in
 * [QualcommEvidence]) follow the events that the bridge really delivered: an event proves the
 * capabilities of its type, and the bridge status proves the modem state, health report and ring
 * buffer. [evidence] keeps the event proofs between app starts and drops them when the bridge
 * reports another modem build. See [detailedAvailability].
 *
 * Start: starts the shared bridge client. The client sends the mask set of the current mode, which
 * the app's session values give. [requestedMaskSet] holds the mask set of the start config for
 * them. The client keeps its own resume point, so the start config's sequence number is not used:
 * after a reconnect the bridge sends the events after the last acknowledged one, and a gap marker
 * for the events that it no longer holds.
 *
 * Stop: stops the bridge client. The bridge restores the modem log masks when the session ends.
 *
 * The provider logs nothing, so no identifier can reach a log.
 */
public class QualcommObservationProvider internal constructor(
    private val link: BridgeLink,
    private val scope: CoroutineScope,
    private val evidence: QualcommEvidenceStore = QualcommEvidenceStore.NONE,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val activeSlots: () -> Set<Int> = { emptySet() },
) : ObservationProvider {

    private val lifecycle = Mutex()
    private val running = MutableStateFlow<ObservationConfig?>(null)
    private val collecting = AtomicBoolean(false)
    private val lastProbe = AtomicReference<Map<CapabilityId, Availability>?>(null)
    private val seenSources: MutableSet<Source> = ConcurrentHashMap.newKeySet()
    private val delivered = AtomicLong(0L)
    private val mutableHealth = MutableStateFlow(ProviderHealth.STOPPED)
    private val mutableMaskSet = MutableStateFlow<MaskSet?>(null)
    private val healthLock = Any()

    /** The detailed capabilities that events of this session proved. */
    private val sessionProven: MutableSet<CapabilityId> = ConcurrentHashMap.newKeySet()
    private val evidenceLock = Any()
    private val evidenceSaves = Mutex()

    /**
     * The last SIM settings read (a `SuciProvisioning` event) of each SIM index. It holds no
     * identifier: the protection scheme and the key number only.
     */
    private val lastSuci = ConcurrentHashMap<Int, NormalizedEvent>()

    /** Set at the first proof of the SIM settings capability. A probe turns it into a pending replay. */
    private val suciReplayArmed = AtomicBoolean(false)

    /** Set when a probe reported the capability after the first proof. The next event sends the reads again. */
    private val suciReplayPending = AtomicBoolean(false)

    /** The stored evidence and this session's proofs. Guarded by [evidenceLock]. */
    private var evidenceRecord: EvidenceRecord? = null
    private var evidenceLoaded = false

    /** The SIM slots of this phone, read at each start. Empty when not known: no event is moved then. */
    @Volatile private var knownSlots: Set<Int> = emptySet()

    @Volatile private var lastEventWallMs: Long? = null

    @Volatile private var droppedAtStart: Long = 0L

    @Volatile private var linkActiveSinceStart: Boolean = false

    private var watchJob: Job? = null

    override val backendId: String = BACKEND_ID

    override val meta: PluginMeta = PluginMeta(
        id = PLUGIN_ID,
        version = PLUGIN_VERSION,
        apiLevels = CORE_API_LEVEL..CORE_API_LEVEL,
        requires = setOf(QualcommCapabilities.ROOT),
        provides = QualcommCapabilities.PROVIDED,
    )

    override val health: StateFlow<ProviderHealth> = mutableHealth.asStateFlow()

    /** The mask set of the running start config, or null while stopped. The session values read it. */
    public val requestedMaskSet: StateFlow<MaskSet?> = mutableMaskSet.asStateFlow()

    /**
     * Waits for a settled bridge status only while the client connects or waits for the first
     * `Health` frame, never longer than the probe timeout. A probe never starts the client,
     * because a connection applies modem log masks.
     */
    override suspend fun probe(ctx: ProbeContext): Map<CapabilityId, Availability> {
        val current = link.health.value
        val settled = if (isTransient(current)) {
            withTimeoutOrNull(ctx.timeout) { link.health.first { !isTransient(it) } } ?: link.health.value
        } else {
            current
        }
        val base = qualcommAvailability(settled, seenSources.toSet())
        val proven = withContext(ioDispatcher) { provenCapabilities() }
        val result = LinkedHashMap<CapabilityId, Availability>(base)
        result.putAll(detailedAvailability(settled, proven, base))
        lastProbe.set(result)
        // The probe now reports the SIM settings capability that the first read proved. The next
        // event that passes sends the kept reads again, after the analyzers that wait for it start.
        if (result[QualcommEvidence.SIM_SUCI_PROFILE]?.status == AvailabilityStatus.AVAILABLE &&
            suciReplayArmed.compareAndSet(true, false)
        ) {
            suciReplayPending.set(true)
        }
        return result
    }

    /** The detailed capabilities that events proved: in this session or stored for this build. */
    internal fun provenCapabilities(): Set<CapabilityId> = synchronized(evidenceLock) {
        loadEvidenceLocked()
        sessionProven.toSet() + evidenceRecord?.capabilities.orEmpty()
    }

    /**
     * Reads the stored evidence once. A store that fails gives no stored evidence. A record without a
     * modem build proves nothing across app starts: no later event can tell that the modem is the
     * same, so it could stay for ever after the modem stopped sending those messages.
     */
    private fun loadEvidenceLocked() {
        if (evidenceLoaded) return
        evidenceLoaded = true
        evidenceRecord = try {
            evidence.load()?.takeIf { it.modemBuild.isNotEmpty() }
        } catch (e: Exception) {
            null
        }
    }

    /**
     * Adds the proofs of [event]. A modem build that differs from the stored one drops the stored
     * proofs: a new firmware can decode other messages. A change is saved off the event path.
     */
    private fun recordEvidence(event: NormalizedEvent) {
        if (event.suci_provisioning != null) lastSuci[event.sim] = event
        val found = QualcommEvidence.capabilitiesOf(event)
        val build = event.modem_build_info?.ext_build_id
            ?.let(FileQualcommEvidenceStore::cleanBuild)
            ?.takeIf { it.isNotEmpty() }
        if (found.isEmpty() && build == null) return
        val changed = synchronized(evidenceLock) {
            loadEvidenceLocked()
            // The first proof of the SIM settings capability: the analyzers that need it start only
            // after a probe reports it, so they miss this very event. Arm one replay (see events()).
            val suciKey = QualcommEvidence.SIM_SUCI_PROFILE
            if (suciKey in found && suciKey !in sessionProven && suciKey !in evidenceRecord?.capabilities.orEmpty()) {
                suciReplayArmed.set(true)
            }
            sessionProven += found
            var record = evidenceRecord ?: EvidenceRecord.EMPTY
            if (build != null && record.modemBuild != build) {
                record = EvidenceRecord(build, sessionProven.toSet())
            }
            val next = record.copy(capabilities = record.capabilities + found)
            if (next == evidenceRecord) null else next.also { evidenceRecord = it }
        } ?: return
        scope.launch(ioDispatcher) {
            evidenceSaves.withLock {
                // Save the newest record: a later change may have come while this one waited.
                val latest = synchronized(evidenceLock) { evidenceRecord } ?: changed
                try {
                    evidence.save(latest)
                } catch (e: Exception) {
                    // The proofs of this session still count; only the next app start loses them.
                }
            }
        }
    }

    /** The capabilities that the last [probe] proved available. Empty before the first probe. */
    public fun provides(): Set<CapabilityId> =
        lastProbe.get()
            ?.filterValues { it.status == AvailabilityStatus.AVAILABLE }
            ?.keys
            .orEmpty()

    /** The decoder counters from the last bridge `Health` frame, or null when unknown. */
    public fun decoderStats(): DecoderStats? = link.health.value.decoderStats

    override suspend fun start(config: ObservationConfig) {
        lifecycle.withLock {
            if (config.streams.isNotEmpty() && config.streams.none { it in QualcommCapabilities.PROVIDED }) {
                // None of the requested streams comes from this backend.
                stopLocked()
                return
            }
            val wasRunning = running.value != null
            knownSlots = try {
                activeSlots()
            } catch (e: RuntimeException) {
                emptySet()
            }
            mutableMaskSet.value = config.maskSet
            running.value = config
            if (wasRunning) return
            droppedAtStart = droppedOf(link.stats.value)
            delivered.set(0L)
            lastEventWallMs = null
            linkActiveSinceStart = false
            watchJob?.cancel()
            watchJob = scope.launch {
                combine(link.health, link.stats) { health, stats -> health to stats }
                    .collect { (health, stats) -> refreshHealth(health, stats) }
            }
            refreshHealth(link.health.value, link.stats.value)
            link.start()
        }
    }

    override suspend fun stop() {
        lifecycle.withLock { stopLocked() }
    }

    private suspend fun stopLocked() {
        val wasRunning = running.value != null
        watchJob?.cancel()
        watchJob = null
        synchronized(healthLock) {
            running.value = null
            mutableMaskSet.value = null
            mutableHealth.value = if (wasRunning) {
                ProviderHealth(
                    state = ProviderHealth.State.STOPPED,
                    eventsDelivered = delivered.get(),
                    eventsDropped = droppedSince(link.stats.value),
                    lastEventWallMs = lastEventWallMs,
                )
            } else {
                ProviderHealth.STOPPED
            }
        }
        if (wasRunning) link.stop()
    }

    /**
     * The bridge events. Cold: nothing is read from the client before the first [start]. Then the
     * flow reads the client without a break: [stop] stops the client, and the events that the
     * client received before the stop are still delivered, so none is acknowledged and lost.
     * An event whose SIM index is not a SIM slot of this phone (for example the modem log sub ID
     * of "no subscription") goes on as a device-wide event, so no SIM is named for it. Events of
     * SIMs that the start config does not name are left out. Device-wide events always
     * pass. A second collection while one is active fails with [IllegalStateException], because
     * the client allows one collector only.
     */
    override fun events(): Flow<NormalizedEvent> = flow {
        check(collecting.compareAndSet(false, true)) { "The Qualcomm events are already collected" }
        try {
            running.first { it != null }
            link.events.collect { raw ->
                val event = scopedToSlots(raw)
                seenSources += event.source
                recordEvidence(event)
                if (suciReplayPending.compareAndSet(true, false)) {
                    // The SIM settings read arrived before its own proof was reported, so the
                    // analyzers that need the proof were not running to see it. Send the kept
                    // reads once more, now that the proof is reported. The store ignores an
                    // event that it already holds.
                    for (kept in lastSuci.values.sortedBy { it.ts_elapsed_ns }) {
                        if (kept != event && admitted(kept)) emit(kept)
                    }
                }
                if (admitted(event)) {
                    emit(event)
                    delivered.incrementAndGet()
                    lastEventWallMs = event.ts_wall_ms
                    refreshHealth(link.health.value, link.stats.value)
                }
            }
        } finally {
            collecting.set(false)
        }
    }

    /** True when the start config lets [event] pass: its SIM is named, or it is device-wide. */
    private fun admitted(event: NormalizedEvent): Boolean {
        val sims = running.value?.sims.orEmpty()
        return sims.isEmpty() || event.sim == DEVICE_SIM || sims.any { it.index == event.sim }
    }

    /**
     * [event] for a SIM slot of this phone, or [event] with the device scope when its SIM index is
     * not one. When the slots are not known, nothing moves.
     */
    private fun scopedToSlots(event: NormalizedEvent): NormalizedEvent {
        val slots = knownSlots
        return if (slots.isEmpty() || event.sim == DEVICE_SIM || event.sim in slots) event else event.copy(sim = DEVICE_SIM)
    }

    private fun refreshHealth(bridge: BridgeHealth, stats: BridgeClientStats) {
        synchronized(healthLock) {
            if (running.value == null) return
            // The client still reports the stop of an earlier run until its loop starts. That
            // state is not a failure of this run.
            if (bridge.state != BridgeState.STOPPED) linkActiveSinceStart = true
            val state = if (bridge.state == BridgeState.STOPPED && !linkActiveSinceStart) {
                ProviderHealth.State.STARTING
            } else {
                stateOf(bridge)
            }
            mutableHealth.value = ProviderHealth(
                state = state,
                eventsDelivered = delivered.get(),
                eventsDropped = droppedSince(stats),
                lastEventWallMs = lastEventWallMs,
                reasonKey = if (bridge.reason == BridgeReasons.API_MISMATCH) CapabilityReasons.BRIDGE_API_MISMATCH else null,
            )
        }
    }

    private fun droppedSince(stats: BridgeClientStats): Long = (droppedOf(stats) - droppedAtStart).coerceAtLeast(0L)

    /** The events lost on the way: dropped in the bridge before its ring, or in the client queue for a slow collector. */
    private fun droppedOf(stats: BridgeClientStats): Long = stats.droppedByBridge + stats.droppedByClient

    public companion object {
        /** The backend name in each event of this backend. */
        public const val BACKEND_ID: String = "qualcomm"

        /** The plug-in id of this provider. */
        public const val PLUGIN_ID: String = "qualcomm_observation"

        private const val PLUGIN_VERSION: Int = 1
        private const val DEVICE_SIM: Int = -1

        /** States that change soon by themselves: a probe waits for them to end. */
        private fun isTransient(health: BridgeHealth): Boolean =
            health.state == BridgeState.CONNECTING || (health.state == BridgeState.UP && health.status == null)

        /**
         * The provider state for a bridge status. Down, refused or stopped while started is a
         * failure. A modem that does not work makes a connected bridge degraded.
         */
        internal fun stateOf(bridge: BridgeHealth): ProviderHealth.State = when (bridge.state) {
            BridgeState.UNKNOWN, BridgeState.CONNECTING -> ProviderHealth.State.STARTING
            BridgeState.UP -> if (modemNotWorking(bridge.status)) ProviderHealth.State.DEGRADED else ProviderHealth.State.RUNNING
            BridgeState.DOWN, BridgeState.REFUSED, BridgeState.STOPPED -> ProviderHealth.State.FAILED
        }

        /**
         * The provider over the shared bridge client. [evidence] keeps the event proofs between app
         * starts; the default keeps none.
         */
        public fun create(
            client: BridgeClient,
            ioDispatcher: CoroutineDispatcher,
            defaultDispatcher: CoroutineDispatcher,
            evidence: QualcommEvidenceStore = QualcommEvidenceStore.NONE,
            activeSlots: () -> Set<Int> = { emptySet() },
        ): QualcommObservationProvider = QualcommObservationProvider(
            ClientBridgeLink(client),
            CoroutineScope(SupervisorJob() + defaultDispatcher),
            evidence,
            ioDispatcher,
            activeSlots,
        )
    }
}
