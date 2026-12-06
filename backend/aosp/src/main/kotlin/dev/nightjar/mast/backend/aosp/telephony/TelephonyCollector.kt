package dev.nightjar.mast.backend.aosp.telephony

import android.content.Context
import android.os.SystemClock
import dev.nightjar.mast.backend.aosp.nfw.EventStamper
import dev.nightjar.mast.dal.api.capability.Availability
import dev.nightjar.mast.dal.api.capability.AvailabilityConfidence
import dev.nightjar.mast.dal.api.capability.AvailabilityStatus
import dev.nightjar.mast.dal.api.capability.CapabilityCatalog
import dev.nightjar.mast.dal.api.capability.CapabilityId
import dev.nightjar.mast.dal.api.capability.CapabilityReasons
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Job
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.ProducerScope
import kotlinx.coroutines.channels.ReceiveChannel
import kotlinx.coroutines.channels.SendChannel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.merge
import kotlinx.coroutines.flow.onStart
import kotlinx.coroutines.flow.transformWhile
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

import nightjar.contract.v1.CellObserved
import nightjar.contract.v1.NetType
import nightjar.contract.v1.NormalizedEvent
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.coroutines.cancellation.CancellationException

/**
 * Publishes the cell, signal, service state and network type of every active SIM from the
 * Android telephony framework, without hooks.
 *
 * Events: `CellObserved` for serving and neighbour cells, `NetTypeChanged` for data and voice
 * network type changes, and `RegistrationState` for service state changes. Every event has source
 * FW, confidence MEDIUM, backend `aosp`, and the logical SIM slot of its subscription in `sim`.
 * [SimTelephonyTracker] describes what each event holds.
 *
 * Each active subscription gets its own callbacks and its own coroutine, so the events of one SIM
 * keep the order of its framework callbacks. When the active subscriptions change, the
 * collector removes the callbacks of the subscriptions that went away or moved to another slot
 * and registers callbacks for the new ones. The cancellation of the collection removes all
 * callbacks.
 *
 * Each SIM also asks the modem for its cells. There is no timer. A request runs at once, when the
 * location access of the app changes, and [CELL_REQUEST_SETTLE_MS] after each event that can
 * change the serving cell: a registration or network type change. A signal change or the screen
 * turning on asks for nothing. Many modems report
 * cells only when asked. When the location permissions of the app change (for example background location was
 * granted after the start), the SIM registers its callbacks again: the framework silently drops a
 * cell listener that registers without location access, and does not add it back by itself.
 *
 * Failures never stop the collection: a missing permission or a framework error marks the listener
 * or the SIM as failed in [status], and the other listeners and SIMs continue.
 */
public class TelephonyCollector internal constructor(
    private val source: TelephonySource,
    private val stamper: EventStamper,
    private val selfInduced: SelfInducedNetTypeWindow,
    private val readDispatcher: CoroutineDispatcher,
    private val elapsedNanos: () -> Long,
) {
    /** The overall state of the collector. */
    public enum class State {
        /** Not collected. */
        STOPPED,

        /** Collected, the first subscription read is not complete. */
        STARTING,

        /** Every SIM has its listeners. Also when no SIM is active. */
        RUNNING,

        /**
         * At least one SIM lost a listener that the events need (cell info, signal strengths,
         * service state or display info). The other listeners continue. The physical channel
         * listener does not count: it needs a privileged permission, and without it only the
         * bandwidth of 5G cells is missing.
         *
         * Also when the subscription listener could not register or stopped: the SIMs found so
         * far stay watched, but a SIM change is not seen until the next collection.
         */
        DEGRADED,

        /**
         * No events can come: the phone has no telephony, the app may not read the
         * subscriptions (phone-state permission missing), the subscription read failed, or no SIM
         * could register a needed listener.
         */
        UNAVAILABLE,
    }

    /**
     * The state of the collector and, per SIM slot, the listeners that could not register.
     */
    public data class Status(
        val state: State,
        val failedListeners: Map<Int, Set<TelephonyListener>> = emptyMap(),
    )

    /** One SIM that the collection watches. Written by its coroutine, read by [refreshStatus]. */
    private class SimRun(val slot: Int) {
        @Volatile var failed: Set<TelephonyListener> = emptySet()
        var job: Job? = null
    }

    private val active = AtomicBoolean(false)
    private val statusLock = Any()
    private val runs = ConcurrentHashMap<Int, SimRun>()

    @Volatile private var collecting: Boolean = false

    @Volatile private var subscriptionsState: State = State.STARTING

    @Volatile private var subscriptionListenerLost: Boolean = false
    private val seenTimingAdvance = AtomicBoolean(false)
    private val seenBandwidth = AtomicBoolean(false)

    /**
     * The network type families (see [neighbourFamily]) for which a cell report held at least one
     * neighbour. The framework reports neighbours for some network types only (for example LTE but
     * not NR on some phones), so an empty list proves nothing until a neighbour was seen on that type.
     */
    private val neighbourFamiliesSeen: MutableSet<NetType> = ConcurrentHashMap.newKeySet()

    /** The network type family of the last serving cell report of each SIM slot. */
    private val servingFamilyBySlot = ConcurrentHashMap<Int, NetType>()
    private val mutableStatus = MutableStateFlow(Status(State.STOPPED))

    /** The current [Status]. */
    public val status: StateFlow<Status> = mutableStatus.asStateFlow()

    /** The number of framework callbacks dropped because the collector did not take them fast enough. */
    public val dropped: Long
        get() = source.dropped

    /**
     * Reports which capabilities the collector can supply now, from the telephony services and
     * the permissions of the app. Timing advance and bandwidth count as available only after a
     * valid value was seen, because many cells and modems never report them.
     */
    public fun probe(): Map<CapabilityId, Availability> {
        val access = source.access()
        val cellsReadable = access.phoneState && access.fineLocation
        return mapOf(
            SERVING_CELL to availability(SERVING_CELL, access.telephony, cellsReadable, confirmed = true),
            NEIGHBOUR_CELLS to availability(NEIGHBOUR_CELLS, access.telephony, cellsReadable, neighboursConfirmed()),
            SIGNAL to availability(SIGNAL, access.telephony, access.phoneState, confirmed = true),
            TIMING_ADVANCE to availability(TIMING_ADVANCE, access.telephony, cellsReadable, seenTimingAdvance.get()),
            BANDWIDTH to availability(BANDWIDTH, access.telephony, cellsReadable, seenBandwidth.get()),
            NET_TYPE to availability(NET_TYPE, access.telephony, access.phoneState, confirmed = true),
            REGISTRATION to availability(REGISTRATION, access.telephony, access.phoneState, confirmed = true),
            NTN_CELL to ntnAvailability(access),
        )
    }

    /**
     * The satellite cell: unavailable when the phone has no radio or the framework has no satellite
     * flag (before Android 15), and needs the phone-state permission. Else degraded: the framework
     * names the satellite cell but gives no satellite ID and no timing advance.
     */
    private fun ntnAvailability(access: TelephonyAccess): Availability = Availability(
        status = when {
            !access.telephony || !access.nonTerrestrialFlag -> AvailabilityStatus.UNAVAILABLE
            !access.phoneState -> AvailabilityStatus.NEEDS_PERMISSION
            else -> AvailabilityStatus.DEGRADED
        },
        reasonKey = CapabilityCatalog.descriptionKeyFor(NTN_CELL),
        requiredLevel = null,
        confidence = AvailabilityConfidence.PROBED,
    )

    /**
     * The events. Cold: the collection registers the framework callbacks and its cancellation
     * removes them. A second collection while one is active fails with [IllegalStateException].
     */
    public fun events(): Flow<NormalizedEvent> = channelFlow {
        check(active.compareAndSet(false, true)) { "The telephony events are already collected" }
        try {
            collecting = true
            subscriptionListenerLost = false
            subscriptionsState = State.STARTING
            refreshStatus()
            if (!source.access().telephony) {
                subscriptionsState = State.UNAVAILABLE
                refreshStatus()
                awaitCancellation()
            }
            source.subscriptionChanges()
                // The first read happens at once. A change between it and the listener
                // registration is not lost: the framework calls the listener once at registration.
                .onStart { emit(Unit) }
                .conflate()
                .collect { onSubscriptions(this@channelFlow, readSubscriptions()) }
            // The subscription listener could not register or ended. The SIMs found so far stay
            // watched until the collection is cancelled, but SIM changes are no longer seen.
            subscriptionListenerLost = true
            refreshStatus()
            awaitCancellation()
        } finally {
            for (run in runs.values) run.job?.cancel()
            runs.clear()
            servingFamilyBySlot.clear()
            collecting = false
            mutableStatus.value = Status(State.STOPPED)
            active.set(false)
        }
    }

    private suspend fun readSubscriptions(): SubscriptionsRead = try {
        withContext(readDispatcher) { source.readSubscriptions() }
    } catch (e: CancellationException) {
        throw e
    } catch (e: RuntimeException) {
        SubscriptionsRead.Failed
    }

    private suspend fun onSubscriptions(scope: ProducerScope<NormalizedEvent>, read: SubscriptionsRead) {
        val wanted = when (read) {
            SubscriptionsRead.PermissionDenied, SubscriptionsRead.Failed -> {
                // Without the subscriptions no SIM can be mapped to its slot. Stop all of them
                // rather than publish events with a slot that may be wrong.
                stopRuns { true }
                subscriptionsState = State.UNAVAILABLE
                refreshStatus()
                return
            }
            is SubscriptionsRead.Active -> validSubscriptions(read.subscriptions)
        }
        subscriptionsState = State.RUNNING
        val slotById = wanted.associate { it.subscriptionId to it.slot }
        stopRuns { (id, run) -> slotById[id] != run.slot }
        for (subscription in wanted) {
            if (runs.containsKey(subscription.subscriptionId)) continue
            val run = SimRun(subscription.slot)
            runs[subscription.subscriptionId] = run
            run.job = scope.launch { watchSim(scope, subscription, run) }
        }
        refreshStatus()
    }

    /**
     * The subscriptions that can be watched: a valid id, a slot from 0 to [MAX_SLOTS] - 1, and at
     * most one subscription per id and per slot (the lowest id wins, so the choice is stable).
     */
    private fun validSubscriptions(subscriptions: List<ActiveSubscription>): List<ActiveSubscription> = subscriptions
        .filter { it.subscriptionId >= 0 && it.slot in 0 until MAX_SLOTS }
        .sortedBy { it.subscriptionId }
        .distinctBy { it.subscriptionId }
        .distinctBy { it.slot }

    /**
     * Stops the SIMs that match [predicate] and waits until their callbacks are removed. A SIM that
     * moved to another slot is started again only after this, so no event of the old slot can
     * follow an event of the new one.
     */
    private suspend fun stopRuns(predicate: (Map.Entry<Int, SimRun>) -> Boolean) {
        val stopped = ArrayList<Job>()
        val stoppedSlots = ArrayList<Int>()
        val iterator = runs.entries.iterator()
        while (iterator.hasNext()) {
            val entry = iterator.next()
            if (predicate(entry)) {
                entry.value.job?.let { job ->
                    job.cancel()
                    stopped += job
                }
                iterator.remove()
                stoppedSlots += entry.value.slot
            }
        }
        stopped.joinAll()
        // A stopped SIM no longer serves: its last network type family proves nothing. Removed after
        // the join, so a report that was still in flight cannot write it back.
        for (slot in stoppedSlots) {
            if (runs.values.none { it.slot == slot }) servingFamilyBySlot.remove(slot)
        }
    }

    private suspend fun watchSim(scope: ProducerScope<NormalizedEvent>, subscription: ActiveSubscription, run: SimRun) {
        val tracker = SimTelephonyTracker(subscription.slot, stamper, selfInduced)
        try {
            var watch = true
            while (watch) {
                // When the cell access changed, register the callbacks again, so that a cell
                // listener that the framework dropped for a missing permission now registers.
                watch = watchUntilCellAccessChanges(scope, subscription, run, tracker)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: RuntimeException) {
            // A framework error ends the callbacks of this SIM. The other SIMs continue, and the
            // next subscription change does not restart it, so the failure stays visible.
            run.failed = TelephonyListener.entries.toSet()
            refreshStatus()
        }
    }

    /**
     * Collects the framework callbacks of one SIM together with the cell requests
     * ([cellRequests]) until the cell access of the app changes. Returns true when it stopped for
     * that change. A framework error ends it with the exception.
     */
    private suspend fun watchUntilCellAccessChanges(
        scope: ProducerScope<NormalizedEvent>,
        subscription: ActiveSubscription,
        run: SimRun,
        tracker: SimTelephonyTracker,
    ): Boolean {
        val accessAtStart = cellAccess()
        val refreshes = Channel<Unit>(Channel.CONFLATED)
        var accessChanged = false
        val callbacks: Flow<SimInput> = source.updates(subscription.subscriptionId).map { SimInput.Update(it) }
        return coroutineScope {
            // The location access of the app changed: the modem is worth asking again.
            val wakeups = launch {
                source.accessChanges().collect { refreshes.trySend(Unit) }
            }
            try {
                merge(callbacks, cellRequests(subscription.subscriptionId, refreshes, accessAtStart))
                    .transformWhile<SimInput, TelephonyUpdate> { input ->
                        when (input) {
                            SimInput.AccessChanged -> accessChanged = true
                            is SimInput.Update -> emit(input.update)
                        }
                        !accessChanged
                    }
                    .collect { update -> onSimUpdate(scope, subscription, run, tracker, refreshes, update) }
            } finally {
                wakeups.cancel()
            }
            accessChanged
        }
    }

    private suspend fun onSimUpdate(
        scope: ProducerScope<NormalizedEvent>,
        subscription: ActiveSubscription,
        run: SimRun,
        tracker: SimTelephonyTracker,
        refreshes: SendChannel<Unit>,
        update: TelephonyUpdate,
    ) {
        if (update is TelephonyUpdate.Listeners) {
            run.failed = update.failed
            refreshStatus()
            return
        }
        if (update is TelephonyUpdate.Service || update is TelephonyUpdate.Display) {
            tracker.onAllowedNetworkTypes(readAllowedNetworkTypes(subscription.subscriptionId), elapsedNanos())
        }
        val cellBefore = tracker.registeredCellKey()
        val events = tracker.onUpdate(update, elapsedNanos())
        // A new registration state, network type or registered cell identity (the service state)
        // means the serving cell can have changed: ask for the cells. Nothing else asks. A signal
        // change leaves the serving cell as it is, and a cell report from the framework already
        // holds the cells.
        val cellMoved = update is TelephonyUpdate.Service && tracker.registeredCellKey() != cellBefore
        if (cellMoved || events.any { it.registration_state != null || it.net_type_changed != null }) {
            refreshes.trySend(Unit)
        }
        for (event in events) {
            event.cell_observed?.let { cell ->
                if (cell.timing_advance != null) seenTimingAdvance.set(true)
                if (cell.bandwidth_khz != null) seenBandwidth.set(true)
                noteServingCell(run.slot, cell)
            }
            // A stopped SIM sends nothing more, even when the channel has room.
            currentCoroutineContext().ensureActive()
            scope.send(event)
        }
    }

    /**
     * Asks for the cells of [subscriptionId] at once, then [CELL_REQUEST_SETTLE_MS] after each
     * element of [refreshes]. It waits for an element and never asks on its own. A request that gives no cell
     * emits nothing, so a failed request never clears the cells. Before each request it compares
     * the cell access with [accessAtStart] and emits [SimInput.AccessChanged] and ends when it
     * differs.
     */
    private fun cellRequests(
        subscriptionId: Int,
        refreshes: ReceiveChannel<Unit>,
        accessAtStart: CellAccess,
    ): Flow<SimInput> = flow {
        while (true) {
            if (cellAccess() != accessAtStart) {
                emit(SimInput.AccessChanged)
                return@flow
            }
            val cells = requestCells(subscriptionId)
            if (!cells.isNullOrEmpty()) emit(SimInput.Update(TelephonyUpdate.Cells(cells)))
            // Each request makes the modem report its cells, so the next one waits for an event.
            refreshes.receive()
            delay(CELL_REQUEST_SETTLE_MS)
        }
    }

    private suspend fun requestCells(subscriptionId: Int): List<RawCell>? = try {
        source.requestCells(subscriptionId)
    } catch (e: CancellationException) {
        throw e
    } catch (e: RuntimeException) {
        null
    }

    /** The permissions that decide whether the framework gives cells to the app. */
    private fun cellAccess(): CellAccess = try {
        val access = source.access()
        CellAccess(fineLocation = access.fineLocation, backgroundLocation = access.backgroundLocation)
    } catch (e: RuntimeException) {
        CellAccess(fineLocation = false, backgroundLocation = false)
    }

    private data class CellAccess(val fineLocation: Boolean, val backgroundLocation: Boolean)

    /** One input of a SIM: a framework callback or a cell request result, or a cell access change. */
    private sealed interface SimInput {
        data class Update(val update: TelephonyUpdate) : SimInput

        data object AccessChanged : SimInput
    }

    private suspend fun readAllowedNetworkTypes(subscriptionId: Int): Map<Int, Long>? = try {
        withContext(readDispatcher) { source.readAllowedNetworkTypes(subscriptionId) }
    } catch (e: CancellationException) {
        throw e
    } catch (e: RuntimeException) {
        null
    }

    private fun refreshStatus() {
        synchronized(statusLock) {
            if (!collecting) return
            val current = runs.values.toList()
            val state = when {
                subscriptionsState != State.RUNNING -> subscriptionsState
                current.isNotEmpty() && current.all { it.failed.containsAll(NEEDED_LISTENERS) } -> State.UNAVAILABLE
                subscriptionListenerLost -> State.DEGRADED
                current.any { run -> run.failed.any { it in NEEDED_LISTENERS } } -> State.DEGRADED
                else -> State.RUNNING
            }
            val failed = current.filter { it.failed.isNotEmpty() }.associate { it.slot to it.failed }
            mutableStatus.value = Status(state, failed)
        }
    }

    /**
     * Records the serving network type family of [slot] and, when the serving cell report held
     * neighbours, that this family delivers neighbours. Neighbour cells themselves say nothing
     * about the serving family (an LTE anchor next to an NR cell), so only the serving record counts.
     */
    private fun noteServingCell(slot: Int, cell: CellObserved) {
        if (!cell.serving) return
        val family = neighbourFamily(cell.cell?.net_type ?: return) ?: return
        servingFamilyBySlot[slot] = family
        if (cell.neighbour_count > 0) neighbourFamiliesSeen.add(family)
    }

    /**
     * True when at least one SIM now serves on a network type family for which a neighbour was
     * seen. False before any cell report, and on a family that never delivered a neighbour: the
     * claim stays unverified, so an analyzer that needs neighbours does not read an empty list as
     * "no neighbours".
     */
    private fun neighboursConfirmed(): Boolean =
        servingFamilyBySlot.values.any { it in neighbourFamiliesSeen }

    /** The network type families for which a neighbour was seen. */
    internal fun neighbourFamiliesSeen(): Set<NetType> = neighbourFamiliesSeen.toSet()

    private fun availability(
        capability: CapabilityId,
        telephony: Boolean,
        permitted: Boolean,
        confirmed: Boolean,
    ): Availability = when {
        !telephony -> Availability(
            status = AvailabilityStatus.UNAVAILABLE,
            reasonKey = CapabilityCatalog.descriptionKeyFor(capability),
            requiredLevel = null,
            confidence = AvailabilityConfidence.PROBED,
        )
        !permitted -> Availability(
            status = AvailabilityStatus.NEEDS_PERMISSION,
            reasonKey = CapabilityCatalog.descriptionKeyFor(capability),
            requiredLevel = null,
            confidence = AvailabilityConfidence.PROBED,
        )
        !confirmed -> Availability(
            status = AvailabilityStatus.UNVERIFIED,
            reasonKey = CapabilityReasons.UNVERIFIED,
            requiredLevel = null,
            confidence = AvailabilityConfidence.INFERRED,
        )
        else -> Availability(
            status = AvailabilityStatus.AVAILABLE,
            reasonKey = CapabilityCatalog.descriptionKeyFor(capability),
            requiredLevel = null,
            confidence = AvailabilityConfidence.PROBED,
        )
    }

    public companion object {
        /** The serving cell identity and its values. */
        public val SERVING_CELL: CapabilityId = CapabilityId("obs.cell.serving")

        /** The neighbour cells. */
        public val NEIGHBOUR_CELLS: CapabilityId = CapabilityId("obs.cell.neighbours")

        /** The signal values of the serving cell. */
        public val SIGNAL: CapabilityId = CapabilityId("obs.cell.signal")

        /** The timing advance of the serving cell. */
        public val TIMING_ADVANCE: CapabilityId = CapabilityId("obs.cell.timing_advance")

        /** The downlink bandwidth of the serving cell. */
        public val BANDWIDTH: CapabilityId = CapabilityId("obs.cell.bandwidth")

        /** The current network type. */
        public val NET_TYPE: CapabilityId = CapabilityId("obs.net_type.current")

        /** The registration (service) state. */
        public val REGISTRATION: CapabilityId = CapabilityId("obs.reg.state")

        /** The satellite (NTN) cell of a SIM, from the service state. */
        public val NTN_CELL: CapabilityId = CapabilityId("obs.ntn.cell")

        /** The capabilities that this collector supplies. */
        public val CAPABILITIES: Set<CapabilityId> =
            setOf(SERVING_CELL, NEIGHBOUR_CELLS, SIGNAL, TIMING_ADVANCE, BANDWIDTH, NET_TYPE, REGISTRATION, NTN_CELL)

        /**
         * The family of a serving cell network type for the neighbour claim. Standalone and
         * non-standalone NR are one family. Types that have no neighbour list (none, wireless
         * LAN, unknown) have no family.
         */
        internal fun neighbourFamily(type: NetType): NetType? = when (type) {
            NetType.NET_TYPE_NR_NSA, NetType.NET_TYPE_NR_SA -> NetType.NET_TYPE_NR_SA
            NetType.NET_TYPE_GSM, NetType.NET_TYPE_UMTS, NetType.NET_TYPE_LTE,
            NetType.NET_TYPE_NTN_NB_IOT, NetType.NET_TYPE_NTN_NR -> type
            NetType.NET_TYPE_UNSPECIFIED, NetType.NET_TYPE_IWLAN, NetType.NET_TYPE_NONE -> null
        }

        /** More slots than any phone has. Guards against a broken slot index. */
        internal const val MAX_SLOTS: Int = 8

        /** The wait after a registration, network type, signal or screen event before the cells are asked for. */
        internal const val CELL_REQUEST_SETTLE_MS: Long = 2_000L

        private val NEEDED_LISTENERS: Set<TelephonyListener> = setOf(
            TelephonyListener.CELL_INFO,
            TelephonyListener.SIGNAL_STRENGTHS,
            TelephonyListener.SERVICE_STATE,
            TelephonyListener.DISPLAY_INFO,
        )

        /**
         * A collector on the Android telephony framework.
         *
         * [stamper] must use source FW and the sequence counter that all FW collectors of this
         * backend share. [selfInduced] is the window that the allowed network types action
         * records into. [readDispatcher] runs the blocking framework reads (an IO dispatcher).
         */
        public fun create(
            context: Context,
            stamper: EventStamper,
            selfInduced: SelfInducedNetTypeWindow,
            readDispatcher: CoroutineDispatcher,
        ): TelephonyCollector = TelephonyCollector(
            source = AndroidTelephonySource(context.applicationContext),
            stamper = stamper,
            selfInduced = selfInduced,
            readDispatcher = readDispatcher,
            elapsedNanos = SystemClock::elapsedRealtimeNanos,
        )
    }
}
