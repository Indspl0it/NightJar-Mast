package dev.nightjar.mast.app.wiring.correlation

import android.os.SystemClock
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import dagger.multibindings.IntoSet
import dev.nightjar.mast.app.wiring.contextbus.AnalyzerEventBus
import dev.nightjar.mast.app.wiring.resume.ResumeSignal
import dev.nightjar.mast.app.wiring.startup.AppStartOrder
import dev.nightjar.mast.app.wiring.startup.AppStartScope
import dev.nightjar.mast.app.wiring.startup.AppStartTask
import dev.nightjar.mast.context.gates.WitnessQuery
import dev.nightjar.mast.context.state.ContextRecord
import dev.nightjar.mast.context.state.ContextRecords
import dev.nightjar.mast.context.state.freshOrNull
import dev.nightjar.mast.core.api.event.EventBus
import dev.nightjar.mast.core.api.event.EventFilter
import dev.nightjar.mast.core.api.event.EventType
import dev.nightjar.mast.core.api.model.detection.GateResult
import dev.nightjar.mast.core.api.security.NjLog
import dev.nightjar.mast.dal.api.plugin.SimSlot
import dev.nightjar.mast.dal.api.provider.SimProvider
import dev.nightjar.mast.detection.analyzers.second_sim_witness.SecondSimWitness
import dev.nightjar.mast.detection.analyzers.second_sim_witness.SimView
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.launch
import nightjar.contract.v1.NormalizedEvent
import nightjar.contract.v1.RegistrationState
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import javax.inject.Provider
import javax.inject.Singleton

/**
 * The rule-based second SIM witness as the witness query of the context gates.
 *
 * It answers only for a reason that a witness rule lists. For a reason with no rule, or when the
 * rules did not load, it gives null, so the witness log of the context decides. Its result fires
 * only when the other SIM, on a different home network, showed the same behaviour and the rule
 * lowers; unknown never fires.
 *
 * @param nowNs the elapsed real-time clock, in nanoseconds.
 */
class SecondSimWitnessQuery(
    private val witness: SecondSimWitness,
    private val nowNs: () -> Long,
) : WitnessQuery {
    override fun query(sim: SimSlot, reason: String, atElapsedNs: Long, own: ContextRecord?, other: ContextRecord?): GateResult? {
        val now = nowNs()
        val result = witness.query(
            sim = sim,
            signalKey = reason,
            at = atElapsedNs,
            own = viewOf(sim, own, now),
            other = other?.let { viewOf(it.sim, it, now) },
            nowNs = now,
        )
        return if (result.ruleId == null) null else result.gateResult
    }

    internal companion object {
        private val REGISTERED = setOf(
            RegistrationState.State.STATE_REGISTERED_HOME,
            RegistrationState.State.STATE_REGISTERED_ROAMING,
        )

        /** What the witness needs of one SIM. A stale or missing registration state is unknown. */
        fun viewOf(sim: SimSlot, record: ContextRecord?, nowNs: Long): SimView {
            val state = record?.registrationState.freshOrNull(nowNs)
            return SimView(sim = sim, homePlmn = record?.homePlmn, registered = state?.let { it in REGISTERED })
        }
    }
}

/**
 * Feeds the rule-based second SIM witness with the registration and system information events of
 * every SIM, from the analyzer view of the bus. An event that makes the witness throw is counted
 * and the next one goes on. A failed or ended bus flow is collected again at the next [resume] event.
 */
class SecondSimWitnessFeed(
    private val witness: () -> SecondSimWitness,
    private val events: () -> Flow<NormalizedEvent>,
    private val resume: ResumeSignal,
) {
    private val started = AtomicBoolean(false)
    private val failures = AtomicLong(0L)

    /** Events that made the witness throw, and bus flows that failed or ended. */
    val failureCount: Long get() = failures.get()

    /** Starts the feed in [scope]. Returns false when it was already started. */
    fun start(scope: CoroutineScope): Boolean {
        if (!started.compareAndSet(false, true)) return false
        scope.launch {
            val target = witness()
            resume.runOnEachEvent(
                onFailure = { e ->
                    NjLog.w(TAG, "The witness feed lost the bus.", e)
                    failures.incrementAndGet()
                },
            ) {
                events().collect { event ->
                    try {
                        target.observe(event)
                    } catch (e: CancellationException) {
                        throw e
                    } catch (_: Exception) {
                        failures.incrementAndGet()
                    }
                }
                // The flow ended without an error. Count it, then wait for an event.
                failures.incrementAndGet()
            }
        }
        return true
    }

    companion object {
        /** The events that the witness reads. */
        val FILTER: EventFilter = EventFilter(types = setOf(EventType.REGISTRATION_STATE, EventType.SYSTEM_INFO_OBSERVED))

        private const val TAG = "NightJarWitness"
    }
}

/**
 * Feeds the home network of each SIM from the SIM provider to the context records.
 *
 * The second SIM witness compares the home networks of the two SIMs, and the roaming gate compares
 * the home network with the serving one. Without this feed the records never hold a home network,
 * so both gates read "network unknown" on every phone, also with two active SIMs on different
 * operators.
 *
 * It reads the home network of every slot at each change of the SIM provider slots, and the home
 * network of the SIM of each registration or system information event (the SIM provider keeps the
 * last good read in memory, so this read never blocks). A SIM that left the slot gives no home
 * network, so its record is cleared. A read that throws keeps the old value and is counted. A failed
 * or ended source is collected again at the next [resume] event. Nothing in here has a timer.
 */
class HomeNetworkFeed(
    private val sims: () -> SimProvider,
    private val records: () -> ContextRecords,
    private val events: () -> Flow<NormalizedEvent>,
    private val resume: ResumeSignal,
) {
    private val started = AtomicBoolean(false)
    private val failures = AtomicLong(0L)

    /** Home network reads that threw, and sources that failed or ended. */
    val failureCount: Long get() = failures.get()

    /** Starts the feed in [scope]. Returns false when it was already started. */
    fun start(scope: CoroutineScope): Boolean {
        if (!started.compareAndSet(false, true)) return false
        scope.launch {
            launch {
                resume.runOnEachEvent(onFailure = ::noteLoss) {
                    val provider = sims()
                    val target = records()
                    // The slots flow is a StateFlow: its collect never returns. The source ends only by a
                    // cancel or a throw, and a throw reaches noteLoss through runOnEachEvent.
                    provider.slots.collect { syncAll(provider, target) }
                }
            }
            launch {
                resume.runOnEachEvent(onFailure = ::noteLoss) {
                    val provider = sims()
                    val target = records()
                    events().collect { event ->
                        if (event.sim < 0) {
                            syncAll(provider, target)
                        } else {
                            target.slots.firstOrNull { it.index == event.sim }?.let { sync(provider, target, it) }
                        }
                    }
                    failures.incrementAndGet()
                }
            }
        }
        return true
    }

    private fun noteLoss(e: Exception) {
        NjLog.w(TAG, "The home network feed lost a source.", e)
        failures.incrementAndGet()
    }

    private suspend fun syncAll(provider: SimProvider, target: ContextRecords) {
        for (slot in target.slots) sync(provider, target, slot)
    }

    private suspend fun sync(provider: SimProvider, target: ContextRecords, slot: SimSlot) {
        val home = try {
            provider.homePlmn(slot)
        } catch (e: CancellationException) {
            throw e
        } catch (@Suppress("TooGenericExceptionCaught") e: Exception) {
            // An unreadable home network keeps the last value: unknown never clears a known value.
            failures.incrementAndGet()
            return
        }
        val record = target.record(slot)?.value ?: return
        if (record.homePlmn != home) target.setHomePlmn(slot, home)
    }

    private companion object {
        private const val TAG = "NightJarWitness"
    }
}

/**
 * Wires the rule-based second SIM witness: the query of the context gates, and the event feed at
 * app start. The detection sink adds each finding (see the detection wiring). It also wires the
 * feed of the home network of each SIM that the witness compares.
 */
@Module
@InstallIn(SingletonComponent::class)
object SecondSimWitnessWiringModule {
    @Provides
    @Singleton
    fun homeNetworkFeed(
        sims: Provider<SimProvider>,
        records: Provider<ContextRecords>,
        @AnalyzerEventBus bus: Provider<EventBus>,
        resume: ResumeSignal,
    ): HomeNetworkFeed = HomeNetworkFeed(
        sims = { sims.get() },
        records = { records.get() },
        events = { bus.get().events(SecondSimWitnessFeed.FILTER) },
        resume = resume,
    )

    @Provides
    @IntoSet
    fun homeNetworkFeedTask(feed: Provider<HomeNetworkFeed>, @AppStartScope scope: CoroutineScope): AppStartTask =
        object : AppStartTask {
            override val name: String = HOME_FEED_TASK
            override val order: Int = AppStartOrder.DEFAULT

            override fun start() {
                feed.get().start(scope)
            }
        }

    @Provides
    @Singleton
    fun witnessQuery(witness: SecondSimWitness): WitnessQuery =
        SecondSimWitnessQuery(witness) { SystemClock.elapsedRealtimeNanos() }

    @Provides
    @Singleton
    fun witnessFeed(
        witness: Provider<SecondSimWitness>,
        @AnalyzerEventBus bus: Provider<EventBus>,
        resume: ResumeSignal,
    ): SecondSimWitnessFeed = SecondSimWitnessFeed(
        witness = { witness.get() },
        events = { bus.get().events(SecondSimWitnessFeed.FILTER) },
        resume = resume,
    )

    @Provides
    @IntoSet
    fun witnessFeedTask(feed: Provider<SecondSimWitnessFeed>, @AppStartScope scope: CoroutineScope): AppStartTask =
        object : AppStartTask {
            override val name: String = FEED_TASK
            override val order: Int = AppStartOrder.DEFAULT

            override fun start() {
                feed.get().start(scope)
            }
        }

    /** The name of the feed task in logs. */
    const val FEED_TASK: String = "second_sim_witness_feed"

    /** The name of the home network feed task in logs. */
    const val HOME_FEED_TASK: String = "home_network_feed"
}
