package dev.nightjar.mast.app.wiring.baseline

import android.content.Context
import android.os.SystemClock
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.android.qualifiers.ApplicationContext
import dagger.hilt.components.SingletonComponent
import dagger.multibindings.IntoSet
import dev.nightjar.mast.app.wiring.resume.ResumeSignal
import dev.nightjar.mast.app.wiring.sim.SimRegistryModule
import dev.nightjar.mast.app.wiring.startup.AppStartScope
import dev.nightjar.mast.app.wiring.startup.AppStartTask
import dev.nightjar.mast.baseline.area.AreaLearning
import dev.nightjar.mast.baseline.stats.BaselineStats
import dev.nightjar.mast.baseline.store.BaselinePersistence
import dev.nightjar.mast.baseline.store.BaselineStore
import dev.nightjar.mast.baseline.store.HeldSamplePersistence
import dev.nightjar.mast.context.state.ContextRecords
import dev.nightjar.mast.core.api.event.EventBus
import dev.nightjar.mast.core.api.event.EventFilter
import dev.nightjar.mast.core.api.event.EventType
import dev.nightjar.mast.core.api.security.NjLog
import dev.nightjar.mast.core.api.service.detection.BaselineQuery
import dev.nightjar.mast.core.api.service.detection.IncidentFeed
import dev.nightjar.mast.core.api.service.platform.PreferenceStore
import dev.nightjar.mast.detection.analyzers.common.ModemSubsystems
import dev.nightjar.mast.recorder.location.LocationPrefs
import dev.nightjar.mast.store.api.AreaLearningDao
import dev.nightjar.mast.store.api.BaselineBinDao
import dev.nightjar.mast.store.api.BaselineDao
import dev.nightjar.mast.store.api.BaselineHeldDao
import dev.nightjar.mast.store.api.EventDao
import dev.nightjar.mast.store.api.LocationDao
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.merge
import kotlinx.coroutines.launch
import java.time.ZoneId
import java.util.Optional
import javax.inject.Provider
import javax.inject.Singleton

/**
 * Binds the baseline engine and the baseline read access of the analyzers.
 *
 * The analyzers that compare a value with what is normal take [BaselineQuery] as an optional
 * binding. This module fills it from the engine, with the SIM of each slot from the SIM rows.
 *
 * At app start it runs the baseline feed: [BaselineProducer] reads the bus and puts samples into
 * the [BaselineStore], which holds the samples of a SIM during an open incident and folds them in
 * only when the incident closes as Info. The store restores and saves the bins in the `baselines`
 * table through [DaoBaselinePersistence].
 */
@Module
@InstallIn(SingletonComponent::class)
object BaselineWiringModule {
    private const val TAG = "NightJarBaseline"

    /** After the SIM registry, which writes the SIM rows that this follows. */
    const val ORDER: Int = SimRegistryModule.ORDER + 1

    /**
     * The baseline engine, with the learning days and the drift weight of the baselines config
     * file. A missing or broken file keeps the engine defaults (7 days, 0.1 a day), and is logged.
     *
     * The [BaselineStore] keeps the bins across restarts.
     */
    @Provides
    @Singleton
    fun baselineStats(@ApplicationContext context: Context): BaselineStats {
        val read = try {
            val text = context.assets.open(BaselinesConfigReader.ASSET).use { it.readBytes().decodeToString() }
            BaselinesConfigReader.parse(text)
        } catch (e: Exception) {
            NjLog.w(TAG, "The baselines config file could not be read; the engine defaults are used.", e)
            BaselinesConfigReader.parse("")
        }
        read.problems.forEach { NjLog.w(TAG, it) }
        return BaselineStats(
            config = read.config,
            nowMs = System::currentTimeMillis,
            zone = { ZoneId.systemDefault() },
        )
    }

    @Provides
    @Singleton
    fun simSlotHashes(): SimSlotHashes = SimSlotHashes()

    @Provides
    @Singleton
    fun baselinePersistence(binDao: BaselineBinDao, rowDao: BaselineDao): BaselinePersistence =
        DaoBaselinePersistence(binDao, rowDao)

    @Provides
    @Singleton
    fun heldSamplePersistence(dao: BaselineHeldDao): HeldSamplePersistence = DaoHeldSamplePersistence(dao)

    @Provides
    @Singleton
    fun baselineStore(
        stats: BaselineStats,
        persistence: BaselinePersistence,
        held: HeldSamplePersistence,
    ): BaselineStore = BaselineStore(
        stats = stats,
        persistence = persistence,
        nowMs = System::currentTimeMillis,
        heldPersistence = held,
    )

    @Provides
    @Singleton
    fun areaLearning(dao: AreaLearningDao): AreaLearning = AreaLearning(
        persistence = DaoAreaLearningPersistence(dao),
        zone = { ZoneId.systemDefault() },
    )

    @Provides
    @Singleton
    fun areaPositionHolder(): AreaPositionHolder = AreaPositionHolder()

    @Provides
    @Singleton
    fun areaLearningTracker(
        learning: AreaLearning,
        hashes: SimSlotHashes,
        records: Provider<ContextRecords>,
        position: AreaPositionHolder,
    ): AreaLearningTracker = AreaLearningTracker(
        learning = learning,
        hashes = { hashes.slots.value },
        serving = { slot ->
            val context = records.get().simContext(slot, SystemClock.elapsedRealtimeNanos())
            val plmn = context?.servingPlmn
            val tac = context?.tac
            if (plmn != null && tac != null) ServingTower(plmn.toString(), tac) else null
        },
        position = position::current,
        nowMs = System::currentTimeMillis,
    )

    @Provides
    @Singleton
    fun baselineProducer(
        store: BaselineStore,
        hashes: SimSlotHashes,
        records: Provider<ContextRecords>,
        modemSubsystems: Optional<ModemSubsystems>,
    ): BaselineProducer = BaselineProducer(
        sink = BaselineStoreSink(store),
        hashOf = hashes::hashFor,
        servingPlmn = { slot, elapsedNs -> records.get().simContext(slot, elapsedNs)?.servingPlmn },
        modemSubsystems = modemSubsystems,
    )

    @Provides
    @Singleton
    fun baselineQuery(
        stats: BaselineStats,
        hashes: SimSlotHashes,
        tracker: AreaLearningTracker,
    ): BaselineQuery = BaselineStatsQuery(
        stats = stats,
        hashOf = hashes::hashFor,
        zone = { ZoneId.systemDefault() },
        nowMs = System::currentTimeMillis,
        areaLearned = tracker::isLearned,
    )

    /**
     * Runs the area learning feed: the saved days of each SIM, the SIMs that leave, the position
     * and its setting, and a note of the visit at each event that can change the answer. Each part
     * logs its own failure and the others go on. No timer runs.
     */
    @Provides
    @IntoSet
    fun areaLearningFeedTask(
        tracker: Provider<AreaLearningTracker>,
        learning: Provider<AreaLearning>,
        position: Provider<AreaPositionHolder>,
        hashes: Provider<SimSlotHashes>,
        locations: Provider<LocationDao>,
        preferences: Provider<PreferenceStore>,
        bus: Provider<EventBus>,
        resume: ResumeSignal,
        @AppStartScope scope: CoroutineScope,
    ): AppStartTask = object : AppStartTask {
        override val name: String = "area_learning_feed"
        override val order: Int = ORDER + 1

        override fun start() {
            val holder = position.get()
            val tracking = tracker.get()
            guarded(scope, "The location setting could not be followed for the area learning.") {
                preferences.get().get(LocationPrefs.USE_LOCATION).collect { holder.setAllowed(it) }
            }
            guarded(scope, "The position could not be followed for the area learning.") {
                locations.get().observeLatestFix().collect { row ->
                    holder.setFix(row?.let { AreaPosition(tsMs = it.tsMs, lat = it.lat, lon = it.lon) })
                }
            }
            guarded(scope, "The SIM changes could not be applied to the area learning.") {
                hashes.get().slots.filterNotNull().collect {
                    learning.get().simsChanged(it.values.toSet(), System.currentTimeMillis())
                }
            }
            guarded(scope, "The area learning stopped.") {
                // Any of these can change the area or the day. The tracker does nothing when the
                // answer is the same, and signals that come while it works are merged into one.
                merge(
                    hashes.get().slots.map { },
                    holder.version.map { },
                    resume.generation.map { },
                    bus.get().events(CELL_CONTEXT_FILTER).map { },
                ).conflate().collect { tracking.onSignal() }
            }
        }
    }

    @Provides
    @IntoSet
    fun simSlotHashesTask(
        hashes: Provider<SimSlotHashes>,
        dao: Provider<EventDao>,
        @AppStartScope scope: CoroutineScope,
    ): AppStartTask = object : AppStartTask {
        override val name: String = "baseline_sim_slots"
        override val order: Int = ORDER

        override fun start() {
            scope.launch {
                try {
                    hashes.get().follow(dao.get().observeSims())
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    // The map is already empty, so every baseline reads as not known.
                    NjLog.w(TAG, "The SIM rows could not be followed for the baselines.", e)
                }
            }
        }
    }

    /**
     * Runs the baseline feed: the store start and SIM changes, the bus samples, the observed time
     * ticks, the incident hold and fold, and the saver. Each part logs its own failure and the
     * others go on.
     */
    @Provides
    @IntoSet
    fun baselineFeedTask(
        store: Provider<BaselineStore>,
        producer: Provider<BaselineProducer>,
        hashes: Provider<SimSlotHashes>,
        bus: Provider<EventBus>,
        feed: Provider<IncidentFeed>,
        resume: ResumeSignal,
        @AppStartScope scope: CoroutineScope,
    ): AppStartTask = object : AppStartTask {
        override val name: String = "baseline_feed"
        override val order: Int = ORDER + 1

        override fun start() {
            val baselines = store.get()
            val samples = producer.get()
            val slots = hashes.get().slots
            guarded(scope, "The SIM changes could not be applied to the baselines.") {
                // The first known SIM set starts the store; later sets are SIM changes.
                val first = slots.filterNotNull().first()
                baselines.start(first.values.toSet())
                slots.filterNotNull().collect { baselines.simsChanged(it.values.toSet()) }
            }
            guarded(scope, "The bus samples of the baselines stopped.") {
                bus.get().events(EventFilter(types = FEED_TYPES)).collect { samples.onEvent(it) }
            }
            guarded(scope, "The observed time of the baselines stopped.") {
                // No timer: the observed time moves at each app event and at each cell, registration
                // or position event. A tick adds the whole time since the last tick, so a quiet
                // bus loses no observed time.
                val observe = {
                    samples.tick(
                        System.currentTimeMillis(),
                        SystemClock.elapsedRealtimeNanos(),
                    )
                }
                coroutineScope {
                    // The first value comes at start. Later values: the app comes to the foreground,
                    // the phone unlocks, the bridge session comes up.
                    launch { resume.generation.collect { observe() } }
                    var lastTickMs = Long.MIN_VALUE
                    bus.get().events(CELL_CONTEXT_FILTER).collect {
                        val now = SystemClock.elapsedRealtime()
                        // At most one tick a second, however many events come.
                        if (lastTickMs == Long.MIN_VALUE || now - lastTickMs >= MIN_TICK_SPACING_MS) {
                            lastTickMs = now
                            observe()
                        }
                    }
                }
            }
            guarded(scope, "The incidents could not be followed for the baselines.") {
                val incidents = feed.get()
                // Changes first, so no close between the open list and the change stream is lost.
                guarded(scope, "The incident changes could not be followed for the baselines.") {
                    incidents.changes().collect { samples.onIncident(it) }
                }
                incidents.ready.first { it }
                samples.onOpenIncidents(incidents.open.value)
            }
            guarded(scope, "The baselines could not be saved.") { baselines.runSaver() }
        }
    }

    private fun guarded(scope: CoroutineScope, message: String, block: suspend () -> Unit) {
        scope.launch {
            try {
                block()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                NjLog.w(TAG, message, e)
            }
        }
    }

    /** The events that feed the baselines. */
    private val FEED_TYPES: Set<EventType> = setOf(
        EventType.REJECT_RECEIVED,
        EventType.IDENTITY_REQUESTED,
        EventType.RRC_EVENT_OBSERVED,
        EventType.MODEM_CRASH,
        EventType.MONITORING_GAP,
    )

    /**
     * The events that can change the serving network, the tracking area or the position: the only
     * events that the area learning and the observed time follow. Every other event type is not
     * delivered to these two collectors, so a busy bus costs them nothing.
     */
    internal val CELL_CONTEXT_TYPES: Set<EventType> = setOf(
        EventType.CELL_OBSERVED,
        EventType.SYSTEM_INFO_OBSERVED,
        EventType.NET_TYPE_CHANGED,
        EventType.REGISTRATION_STATE,
        EventType.SIM_CHANGED,
        EventType.POSITION_OBSERVED,
    )

    private val CELL_CONTEXT_FILTER: EventFilter = EventFilter(types = CELL_CONTEXT_TYPES)

    /** The most often that bus events move the observed time: a debounce, not a poll. */
    private const val MIN_TICK_SPACING_MS: Long = 1_000L
}
