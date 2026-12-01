package dev.nightjar.mast.backend.aosp.sim

import android.content.Context
import android.os.SystemClock
import dev.nightjar.mast.dal.api.model.SimInfo
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.onStart
import kotlinx.coroutines.withContext
import nightjar.contract.v1.Confidence
import nightjar.contract.v1.NormalizedEvent
import nightjar.contract.v1.SimChanged
import nightjar.contract.v1.Source
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.coroutines.cancellation.CancellationException

/**
 * Publishes a SIM-change event when a SIM is inserted or removed, when the card in a slot changes,
 * or when an eSIM profile is switched.
 *
 * The raw ICCID never leaves this collector. Each event carries only the keyed hash from
 * [IccidHasher]. When the ICCID cannot be read (no privileged phone-state permission) or the
 * hasher fails, the event has no hash. Changes are then found through the subscription id and the
 * home network of the slot.
 *
 * Every event uses source FW, confidence MEDIUM and backend `aosp`. The event `sim` field is the
 * logical slot index, so each SIM of a dual-SIM phone has its own events.
 *
 * Collect [events] from one place only. The collection loads the slot identities that the last run
 * saved in [SimIdentityStore], reads all slots at the start and compares them, so a SIM swapped or
 * removed while the app or the phone was off is reported on the first read. A slot with no saved
 * identity takes its first reading as a baseline. The collector reads again after each framework
 * trigger and saves the identities after each change. Triggers that arrive during a read are merged
 * into one next read, so a burst of broadcasts gives one event per real change.
 *
 * Change kinds produced: inserted, removed, ICCID changed, eSIM profile enabled and eSIM profile
 * disabled. "ICCID changed" also covers a swap that the framework reports as one step. The
 * collector never produces "eSIM profile added" or "eSIM profile deleted": profiles that are
 * downloaded but not enabled are visible only through the eUICC manager, which needs carrier or
 * system privileges. It never produces "IMSI changed" either, because it does not read the IMSI.
 */
class SimChangeCollector internal constructor(
    private val source: SimStateSource,
    private val hasher: IccidHasher,
    private val identityStore: SimIdentityStore,
    private val readDispatcher: CoroutineDispatcher,
    private val nextSeq: () -> Long,
    private val elapsedRealtimeNanos: () -> Long,
    private val wallClockMillis: () -> Long,
) {
    /** State of the collector, for the backend probe and health. */
    enum class Status {
        /** Not collected. */
        STOPPED,

        /** Collected, no read completed yet. */
        STARTING,

        /** The last read completed and the framework reports changes. */
        RUNNING,

        /**
         * The last read completed, but no framework listener could register. Changes are not
         * reported until the next collection.
         */
        NO_TRIGGERS,

        /** The app does not hold the phone-state permission. The last known slot state is kept. */
        PERMISSION_DENIED,

        /** The last read failed. The last known slot state is kept and the next trigger reads again. */
        READ_FAILED,
    }

    private val active = AtomicBoolean(false)
    private val mutableStatus = MutableStateFlow(Status.STOPPED)
    private val mutableSlots = MutableStateFlow<List<SimInfo>>(emptyList())
    private val mutableIdentityStoreFailed = MutableStateFlow(false)

    /** The current [Status]. */
    val status: StateFlow<Status> = mutableStatus.asStateFlow()

    /** The last known state of every slot, with hashed identities only. Empty before the first read. */
    val slots: StateFlow<List<SimInfo>> = mutableSlots.asStateFlow()

    /**
     * True when the last load or save of [SimIdentityStore] failed. After a failed load the first
     * read is a baseline, so a swap while the app was off can be missed. A later successful save
     * sets it back to false.
     */
    val identityStoreFailed: StateFlow<Boolean> = mutableIdentityStoreFailed.asStateFlow()

    /**
     * SIM-change events. Cold: the collection registers the framework listeners and the
     * cancellation removes them. A second collection while one is active fails with
     * [IllegalStateException].
     */
    fun events(): Flow<NormalizedEvent> = flow {
        check(active.compareAndSet(false, true)) { "The SIM-change events are already collected" }
        try {
            mutableStatus.value = Status.STARTING
            val saved = loadSaved()
            val run = Run(SimChangeTracker(), lastSaved = saved)
            run.tracker.seed(saved.orEmpty())
            source.changes()
                // The first read compares with the saved identities. A change between it and the
                // listener registration is not lost: the subscription listener fires once when it
                // is registered.
                .onStart { emit(SimTrigger.CHANGE) }
                .conflate()
                .collect { trigger ->
                    if (trigger == SimTrigger.UNAVAILABLE) run.noTriggers = true
                    for (event in refresh(run)) emit(event)
                }
        } finally {
            mutableStatus.value = Status.STOPPED
            active.set(false)
        }
    }

    /** State of one collection. Used from the collecting coroutine only. */
    private class Run(val tracker: SimChangeTracker, var lastSaved: Map<Int, StoredIdentity>?) {
        var noTriggers: Boolean = false
    }

    /** The saved identities, or null when the load failed. */
    private suspend fun loadSaved(): Map<Int, StoredIdentity>? {
        val saved = try {
            withContext(readDispatcher) { identityStore.load() }
        } catch (e: CancellationException) {
            throw e
        } catch (e: RuntimeException) {
            null
        }
        mutableIdentityStoreFailed.value = saved == null
        return saved
    }

    /** Saves the identities when they differ from the last saved ones. A failure is retried next time. */
    private suspend fun saveIfChanged(run: Run) {
        val current = run.tracker.stored()
        if (current == run.lastSaved) return
        try {
            withContext(readDispatcher) { identityStore.save(current) }
            run.lastSaved = current
            mutableIdentityStoreFailed.value = false
        } catch (e: CancellationException) {
            throw e
        } catch (e: RuntimeException) {
            mutableIdentityStoreFailed.value = true
        }
    }

    private suspend fun refresh(run: Run): List<NormalizedEvent> {
        val read = try {
            withContext(readDispatcher) { source.read() }
        } catch (e: CancellationException) {
            throw e
        } catch (e: RuntimeException) {
            SimRead.Failed(e.javaClass.simpleName)
        }
        return when (read) {
            SimRead.PermissionDenied -> {
                mutableStatus.value = Status.PERMISSION_DENIED
                emptyList()
            }
            is SimRead.Failed -> {
                mutableStatus.value = Status.READ_FAILED
                emptyList()
            }
            is SimRead.Slots -> {
                val changes = run.tracker.update(read.slots.map { slotIdentityOf(it, hasher) }, read.confirmedSlotCount)
                mutableSlots.value = run.tracker.snapshot()
                saveIfChanged(run)
                mutableStatus.value = if (run.noTriggers) Status.NO_TRIGGERS else Status.RUNNING
                changes.map(::eventOf)
            }
        }
    }

    private fun eventOf(change: SimChange): NormalizedEvent = NormalizedEvent(
        seq = nextSeq(),
        ts_elapsed_ns = elapsedRealtimeNanos(),
        sim = change.slot,
        source = Source.SOURCE_FW,
        confidence = Confidence.CONFIDENCE_MEDIUM,
        backend = BACKEND,
        ts_wall_ms = wallClockMillis(),
        schema_minor = SCHEMA_MINOR,
        sim_changed = SimChanged(
            change = change.change,
            iccid_hash = change.iccidHash,
            esim = change.esim,
        ),
    )

    companion object {
        /** Backend name in each event. */
        const val BACKEND: String = "aosp"

        /** Schema minor version of the events this collector builds. */
        const val SCHEMA_MINOR: Int = 1

        /**
         * A collector on the Android telephony framework.
         *
         * [identityStore] keeps the slot identities between runs (the app binds it to the store).
         * [readDispatcher] runs the blocking framework reads and the store calls (an IO
         * dispatcher). [nextSeq] gives the event sequence number, shared by all framework
         * collectors of this backend.
         */
        fun create(
            context: Context,
            hasher: IccidHasher,
            identityStore: SimIdentityStore,
            readDispatcher: CoroutineDispatcher,
            nextSeq: () -> Long,
        ): SimChangeCollector = SimChangeCollector(
            source = AndroidSimStateSource(context.applicationContext),
            hasher = hasher,
            identityStore = identityStore,
            readDispatcher = readDispatcher,
            nextSeq = nextSeq,
            elapsedRealtimeNanos = SystemClock::elapsedRealtimeNanos,
            wallClockMillis = System::currentTimeMillis,
        )
    }
}
