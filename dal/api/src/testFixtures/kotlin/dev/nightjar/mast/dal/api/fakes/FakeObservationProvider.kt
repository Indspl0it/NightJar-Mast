package dev.nightjar.mast.dal.api.fakes

import dev.nightjar.mast.dal.api.capability.Availability
import dev.nightjar.mast.dal.api.capability.CapabilityId
import dev.nightjar.mast.dal.api.model.ObservationConfig
import dev.nightjar.mast.dal.api.model.ProbeContext
import dev.nightjar.mast.dal.api.model.ProviderHealth
import dev.nightjar.mast.dal.api.plugin.PluginMeta
import dev.nightjar.mast.dal.api.plugin.SimSlot
import dev.nightjar.mast.dal.api.provider.ObservationProvider
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.update
import nightjar.contract.v1.NormalizedEvent

/**
 * An in-memory [ObservationProvider] with a scripted event list and a scripted probe map.
 *
 * [events] is cold: a collector waits until [start]. Then it receives the scripted events and the
 * events from [append], in that order, filtered by the [ObservationConfig]:
 * - `sims`: an empty set allows all. Device-wide events (SIM index -1) always pass.
 * - `fromSeq`: events with a lower `seq` do not pass.
 *
 * The flow stays open while the provider runs and completes at [stop] or at the next [start].
 * Every collector receives the same events in the same order, so tests are deterministic.
 * [health] counts each delivery to each collector.
 *
 * An injected fault makes [probe] or [start] throw [FakeFaultException]. A failed [start] sets
 * [health] to [ProviderHealth.State.FAILED] with the reason key [FAULT_REASON_KEY].
 *
 * @param backendId The backend family name.
 * @param probeResult The map that [probe] returns.
 * @param events The scripted events.
 */
public class FakeObservationProvider(
    override val backendId: String = "fake",
    probeResult: Map<CapabilityId, Availability> = emptyMap(),
    events: List<NormalizedEvent> = emptyList(),
    override val meta: PluginMeta = fakeMeta("fake_observation"),
) : ObservationProvider {
    private val log = MutableStateFlow(events.toList())
    private val session = MutableStateFlow<Session?>(null)
    private val mutableHealth = MutableStateFlow(ProviderHealth.STOPPED)

    /** The calls on this fake. */
    public val callLog: FakeCallLog = FakeCallLog()

    /** The injected faults, keyed by method name. */
    public val faults: FakeFaults = FakeFaults(METHODS)

    /** The map that [probe] returns. */
    @Volatile public var probeResult: Map<CapabilityId, Availability> = probeResult.toMap()

    override val health: StateFlow<ProviderHealth> = mutableHealth.asStateFlow()

    /** The configuration of the running session, or null when the provider is stopped. */
    public val activeConfig: ObservationConfig?
        get() = session.value?.config

    /** Appends [event] to the event list. Running and later collectors receive it in order. */
    public fun append(event: NormalizedEvent) {
        log.update { it + event }
    }

    /** Sets the health, for example to simulate a degraded source. */
    public fun setHealth(value: ProviderHealth) {
        mutableHealth.value = value
    }

    override suspend fun probe(ctx: ProbeContext): Map<CapabilityId, Availability> {
        callLog.record("probe", ctx)
        throwFault("probe")
        return probeResult
    }

    override suspend fun start(config: ObservationConfig) {
        callLog.record("start", config)
        val fault = faults.take("start")
        if (fault != null) {
            if (fault == FakeFault.Hang) awaitCancellation()
            session.value = null
            mutableHealth.value = ProviderHealth(ProviderHealth.State.FAILED, reasonKey = FAULT_REASON_KEY)
            throw FakeFaultException(fault, "start")
        }
        mutableHealth.value = ProviderHealth(ProviderHealth.State.RUNNING)
        session.value = Session(config)
    }

    override suspend fun stop() {
        callLog.record("stop")
        session.value = null
        mutableHealth.value = ProviderHealth.STOPPED
    }

    override fun events(): Flow<NormalizedEvent> {
        callLog.record("events")
        return eventFlow()
    }

    private fun eventFlow(): Flow<NormalizedEvent> = flow {
        val mine = session.filterNotNull().first()
        var index = 0
        while (true) {
            val (snapshot, current) = combine(log, session) { list, run -> list to run }
                .first { (list, run) -> run !== mine || list.size > index }
            if (current !== mine) return@flow
            val event = snapshot[index]
            index += 1
            if (mine.accepts(event)) {
                emit(event)
                mutableHealth.update { health ->
                    if (session.value === mine) {
                        health.copy(eventsDelivered = health.eventsDelivered + 1, lastEventWallMs = event.ts_wall_ms)
                    } else {
                        health
                    }
                }
            }
        }
    }

    private suspend fun throwFault(method: String) {
        val fault = faults.take(method) ?: return
        if (fault == FakeFault.Hang) awaitCancellation()
        throw FakeFaultException(fault, method)
    }

    /** One run between [start] and [stop]. Identity, not equality, marks a run. */
    private class Session(val config: ObservationConfig) {
        private val simIndexes = config.sims.map { it.index }.toSet()

        fun accepts(event: NormalizedEvent): Boolean {
            val simPasses = simIndexes.isEmpty() || event.sim == SimSlot.DEVICE.index || event.sim in simIndexes
            val from = config.fromSeq
            return simPasses && (from == null || event.seq >= from)
        }
    }

    public companion object {
        /** The method names that accept faults. */
        public val METHODS: Set<String> = setOf("probe", "start")

        /** The health reason key after a failed [start]. */
        public const val FAULT_REASON_KEY: String = "fake_fault"
    }
}
