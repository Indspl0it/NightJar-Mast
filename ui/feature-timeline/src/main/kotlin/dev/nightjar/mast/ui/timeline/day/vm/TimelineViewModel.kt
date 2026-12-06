package dev.nightjar.mast.ui.timeline.day.vm

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.Binds
import dagger.BindsOptionalOf
import dagger.Module
import dagger.hilt.InstallIn
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.components.SingletonComponent
import dev.nightjar.mast.core.api.feature.FeatureDescriptorSource
import dev.nightjar.mast.core.api.model.detection.IncidentCategory
import dev.nightjar.mast.core.api.model.detection.InfoFold
import dev.nightjar.mast.core.api.nav.Route
import dev.nightjar.mast.core.api.read.ChangeEntry
import dev.nightjar.mast.core.api.read.JournalReadModel
import dev.nightjar.mast.core.api.read.RangeSummary
import dev.nightjar.mast.core.api.read.RangeSummaryReader
import dev.nightjar.mast.core.api.read.TimeSpan
import dev.nightjar.mast.core.api.read.TimelineDay
import dev.nightjar.mast.core.api.read.TimelineReader
import dev.nightjar.mast.core.api.security.NjLog
import dev.nightjar.mast.core.api.service.dispatch.DefaultDispatcher
import dev.nightjar.mast.core.api.store.IncidentStore
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.mapLatest
import kotlinx.coroutines.flow.onStart
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeParseException
import java.util.Optional
import javax.inject.Inject

/** The wall clock and zone of the timeline screen. Tests give a fixed one. */
interface TimelineClock {
    /** Now, in UTC epoch milliseconds. */
    fun nowMillis(): Long

    /** The local zone. */
    fun zone(): ZoneId

    /** Today in the local zone. */
    fun today(): LocalDate = Instant.ofEpochMilli(nowMillis()).atZone(zone()).toLocalDate()
}

/** The system clock and zone. */
class SystemTimelineClock @Inject constructor() : TimelineClock {
    override fun nowMillis(): Long = System.currentTimeMillis()

    override fun zone(): ZoneId = ZoneId.systemDefault()
}

private data class WindowKey(val range: TimelineRange, val anchor: LocalDate)

private data class ViewKey(
    val filter: TimelineFilter,
    val scope: TimelineScope,
    val category: IncidentCategory? = null,
)

/**
 * The timeline: one day as a ladder per SIM, 7 days as one row per day, or a month as a calendar.
 * Each range has the share of time on each network, the stat tiles and the events, newest first.
 * Info rows are folded under each day, from the incident store.
 *
 * The reads run once for each window. A change of filter, category or scope only builds the list again.
 */
@OptIn(ExperimentalCoroutinesApi::class)
@HiltViewModel
class TimelineViewModel @Inject constructor(
    timelineReader: Optional<TimelineReader>,
    rangeReader: Optional<RangeSummaryReader>,
    descriptorSource: Optional<FeatureDescriptorSource>,
    private val clock: TimelineClock,
    @DefaultDispatcher private val dispatcher: CoroutineDispatcher,
    journalReadModel: Optional<JournalReadModel> = Optional.empty(),
    incidentStore: Optional<IncidentStore> = Optional.empty(),
) : ViewModel() {
    private val reader = timelineReader.orElse(null)
    private val ranges = rangeReader.orElse(null)
    private val descriptors = descriptorSource.orElse(null)
    private val journal = journalReadModel.orElse(null)
    private val incidents = incidentStore.orElse(null)

    private val window = MutableStateFlow(WindowKey(TimelineRange.WEEK, clock.today()))
    private val view = MutableStateFlow(ViewKey(TimelineFilter.ALL, TimelineScope.NONE))
    private val titleKeys = MutableStateFlow<Map<String, String>>(emptyMap())

    init {
        // The titles of the features come from the descriptors, so a change row names its feature.
        viewModelScope.launch(dispatcher) { titleKeys.value = loadTitleKeys() }
    }

    /** The one state of the screen. A reader that throws, now or later, gives "not available". */
    val uiState: StateFlow<TimelineUiState> = window.flatMapLatest { key ->
        val source = reader
        if (source == null) {
            view.map { stateOf(key, it, TimelineContent.Unavailable) }
        } else {
            load(source, key)
                .flatMapLatest { loaded -> view.map { render(key, it, loaded) } }
                .flowOn(dispatcher)
                .onStart { emit(stateOf(key, view.value, TimelineContent.Loading)) }
                .catch { error ->
                    NjLog.w(TAG, "The timeline read failed.", error)
                    emit(stateOf(key, view.value, TimelineContent.Unavailable))
                }
        }
    }.stateIn(
        viewModelScope,
        SharingStarted.WhileSubscribed(STOP_TIMEOUT_MS),
        stateOf(window.value, view.value, TimelineContent.Loading),
    )

    /** Takes the range, day, filter and scope of a route. A missing, bad or future day gives today. */
    fun onRoute(route: Route.Timeline) {
        val today = clock.today()
        window.value = WindowKey(TimelineRange.fromRoute(route.range), parseDay(route.day, today))
        view.value = ViewKey(TimelineFilter.fromRoute(route.filter), TimelineScope.of(route))
    }

    /** Selects All, Alerts or another event filter. It leaves the category. */
    fun selectFilter(filter: TimelineFilter) {
        view.update { it.copy(filter = filter, category = null) }
    }

    /** Selects one category: its alert rows and its Info rows. It resets the event filter to All. */
    fun selectCategory(category: IncidentCategory) {
        view.update { it.copy(filter = TimelineFilter.ALL, category = category) }
    }

    /** Selects the range. The day that the window ends on stays. */
    fun selectRange(range: TimelineRange) {
        window.update { it.copy(range = range) }
    }

    /** Moves the window by one step: [direction] is 1 for later and -1 for earlier. It never passes today. */
    fun step(direction: Int) {
        val today = clock.today()
        window.update { it.copy(anchor = stepAnchor(it.range, it.anchor, today, direction)) }
    }

    /** Shows one day. A future day shows today. */
    fun selectDay(day: LocalDate) {
        val today = clock.today()
        window.value = WindowKey(TimelineRange.DAY, if (day.isAfter(today)) today else day)
    }

    /** Shows the whole range again after a scope narrowed it. The filter stays. */
    fun clearScope() {
        view.update { it.copy(scope = TimelineScope.NONE) }
    }

    /** The range that the screen shows now, for the export sheet. */
    fun exportRange(): Route.ExportRange {
        val key = window.value
        return exportRangeOf(windowOf(key.range, key.anchor, clock.today()), clock.zone(), clock.nowMillis())
    }

    private fun stateOf(key: WindowKey, view: ViewKey, content: TimelineContent): TimelineUiState {
        val controls = TimelineControls(key.range, key.anchor, view.filter, view.scope, view.category)
        return TimelineUiState(controls, windowOf(key.range, key.anchor, clock.today()), content)
    }

    private fun render(key: WindowKey, view: ViewKey, loaded: LoadedRange): TimelineUiState {
        val today = clock.today()
        val win = windowOf(key.range, key.anchor, today)
        val controls = TimelineControls(key.range, key.anchor, view.filter, view.scope, view.category)
        // A day whose first read failed carries no data. When no day was read the range is "not
        // available"; otherwise the day shows as an empty day and the other days show as read.
        if (loaded.days.isNotEmpty() && loaded.days.all { it.readFailed }) {
            return TimelineUiState(controls, win, TimelineContent.Unavailable)
        }
        val usable = if (loaded.days.any { it.readFailed }) {
            LoadedRange(
                loaded.days.filterNot { it.readFailed },
                loaded.summary,
                loaded.changeTitleKeys,
                loaded.changes,
                loaded.installedDay,
                loaded.infoFolds,
            )
        } else {
            loaded
        }
        val ready = buildReady(win, controls, usable, clock.zone(), clock.nowMillis(), today)
        return TimelineUiState(controls, win, ready)
    }

    private fun load(source: TimelineReader, key: WindowKey): Flow<LoadedRange> {
        val today = clock.today()
        val win = windowOf(key.range, key.anchor, today)
        val days = win.readDays(today)
        val dayFlow: Flow<List<TimelineDay>> =
            if (days.isEmpty()) flowOf(emptyList()) else combine(days.map { source.day(it) }) { it.toList() }
        // The Info rows are read again after every change of the day reads, so a new Info incident shows.
        val readWithFolds: Flow<Pair<List<TimelineDay>, List<InfoFold>?>> =
            dayFlow.mapLatest { read -> read to readInfoFolds(win) }
        return combine(readWithFolds, summary(win), titleKeys, changes(win), installedDay(source)) { read, summary, titles, changes, installed ->
            LoadedRange(read.first, summary, titles, changes, installed, read.second)
        }
    }

    /**
     * The Info rows of the window from the incident store. Null when there is no store or the read
     * failed: the list then folds the Info incidents of the day reads (one finding for each incident).
     * A failure is logged and the rest of the range still shows.
     */
    private suspend fun readInfoFolds(win: TimelineWindow): List<InfoFold>? {
        val store = incidents ?: return null
        val zone = clock.zone()
        val fromMs = win.from.atStartOfDay(zone).toInstant().toEpochMilli().coerceAtLeast(0L)
        val toMs = (win.to.plusDays(1).atStartOfDay(zone).toInstant().toEpochMilli() - 1L).coerceAtLeast(fromMs)
        return try {
            store.infoFolds(fromMs, toMs, zone)
        } catch (error: CancellationException) {
            throw error
        } catch (error: Exception) {
            NjLog.w(TAG, "The Info rows did not load. The range folds the Info incidents of the day reads.", error)
            null
        }
    }

    /**
     * The changes that NightJar made in the window, from the change journal. It starts with an empty
     * list, so the day reads do not wait for the journal. A failure is logged once and the range then
     * shows no change rows; the rest of the range still shows.
     */
    private fun changes(win: TimelineWindow): Flow<List<ChangeEntry>> {
        val source = journal ?: return flowOf(emptyList())
        val zone = clock.zone()
        val fromMs = win.from.atStartOfDay(zone).toInstant().toEpochMilli().coerceAtLeast(0L)
        val toMs = win.to.plusDays(1).atStartOfDay(zone).toInstant().toEpochMilli().coerceAtLeast(fromMs)
        return source.changesIn(TimeSpan(fromMs, toMs))
            // Not loaded yet reads as "no change rows": the tracks draw at once, and the rows come
            // when the journal has read. A journal that is slow or ends without a value never holds
            // the screen on "loading".
            .onStart { emit(emptyList()) }
            .catch { error ->
                if (error is CancellationException) throw error
                NjLog.w(TAG, "The change journal read failed. The range shows no change rows.", error)
                emit(emptyList())
            }
    }

    /** The first day of the app on this phone. A failed read gives null, so no day reads "not installed". */
    private fun installedDay(source: TimelineReader): Flow<LocalDate?> =
        source.installedDay().catch { error ->
            if (error is CancellationException) throw error
            NjLog.w(TAG, "The install day did not load. No day reads not installed.", error)
            emit(null)
        }

    /** The summary of a range of days. A failure is logged once and the tiles then use the day reads. */
    private fun summary(win: TimelineWindow): Flow<RangeSummary?> {
        val source = ranges
        if (win.range == TimelineRange.DAY || source == null) return flowOf(null)
        return source.summary(win.from, win.dayCount)
            .map<RangeSummary, RangeSummary?> { it }
            // Not loaded yet reads as "no summary": the tiles use the day reads until it comes.
            .onStart { emit(null) }
            .catch { error ->
                if (error is CancellationException) throw error
                NjLog.w(TAG, "The range summary failed. The tiles use the day reads.", error)
                emit(null)
            }
    }

    private suspend fun loadTitleKeys(): Map<String, String> {
        val source = descriptors ?: return emptyMap()
        return try {
            source.descriptors().associate { it.id to it.title.key }
        } catch (error: CancellationException) {
            throw error
        } catch (error: Exception) {
            NjLog.w(TAG, "The feature titles did not load. A change row shows a general title.", error)
            emptyMap()
        }
    }

    private companion object {
        const val STOP_TIMEOUT_MS = 5_000L
        const val TAG = "TimelineViewModel"
    }
}

/** Parses an ISO day. Null, invalid or future days give [today]. */
fun parseDay(value: String?, today: LocalDate): LocalDate {
    if (value.isNullOrBlank()) return today
    val day = try {
        LocalDate.parse(value)
    } catch (_: DateTimeParseException) {
        return today
    }
    return if (day.isAfter(today)) today else day
}

/** The bindings of the timeline screen. The readers are optional until a production one binds. */
@Module
@InstallIn(SingletonComponent::class)
abstract class TimelineModule {
    @BindsOptionalOf
    abstract fun timelineReader(): TimelineReader

    @BindsOptionalOf
    abstract fun rangeSummaryReader(): RangeSummaryReader

    @BindsOptionalOf
    abstract fun journalReadModel(): JournalReadModel

    @BindsOptionalOf
    abstract fun featureDescriptorSource(): FeatureDescriptorSource

    @BindsOptionalOf
    abstract fun incidentStore(): IncidentStore

    @Binds
    abstract fun clock(clock: SystemTimelineClock): TimelineClock
}
