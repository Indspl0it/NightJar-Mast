package dev.nightjar.mast.ui.protect.rules.places

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.BindsOptionalOf
import dagger.Module
import dagger.hilt.InstallIn
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.components.SingletonComponent
import dagger.multibindings.Multibinds
import dev.nightjar.mast.core.api.model.policy.Level
import dev.nightjar.mast.core.api.read.PlaceReader
import dev.nightjar.mast.core.api.read.PlaceSummary
import dev.nightjar.mast.core.api.read.ProtectionState
import dev.nightjar.mast.core.api.read.ProtectionStateReader
import dev.nightjar.mast.core.api.security.NjLog
import dev.nightjar.mast.core.api.trigger.Trigger
import dev.nightjar.mast.core.api.trigger.TriggerKind
import dev.nightjar.mast.core.api.trigger.TriggerState
import java.util.Optional
import javax.inject.Inject
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onStart
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** The state of the place trigger, for the header of the screen. */
sealed interface TriggerRowState {
    /** No place trigger is installed. */
    data object NotAvailable : TriggerRowState

    /** The trigger reports no state yet, or its state could not be read. */
    data object Unknown : TriggerRowState

    /** No place is switched on, so the rule changes nothing. */
    data object NotSetUp : TriggerRowState

    /** A place is on, and no trigger reports when it applies. */
    data object On : TriggerRowState

    /** The phone is outside every place. */
    data object Waiting : TriggerRowState

    /** The phone is inside a place. */
    data object Active : TriggerRowState
}

/** A one-line notice on the places rules screen. */
enum class PlacesNotice {
    /** No place store is bound. Nothing changed. */
    NOT_AVAILABLE_YET,

    /** The place is saved. */
    SAVED,

    /** The place is deleted. */
    DELETED,

    /** NightJar has no location permission, so it cannot save this place. */
    NO_PERMISSION,

    /** No satellite fix came in time. Nothing is saved. */
    NO_LOCATION,

    /** The list of places is full. Nothing is saved. */
    FULL,

    /** The change could not be saved, or the place is gone. Nothing changed. */
    FAILED,

    /** The map data no longer has the boundary of the city. Nothing is saved. */
    NO_BOUNDARY,
}

/**
 * One saved place in the list.
 *
 * @property number The place number for the screen, from 1, in stored order. It names a place that
 *   has no stored name.
 * @property level The level inside the place, or null for a set of shield values.
 * @property name The name of the place, or null when the place reader does not know the place.
 * @property lat The latitude of the centre, only for the map preview. Null when unknown.
 * @property lon The longitude of the centre, only for the map preview. Null when unknown.
 */
data class PlaceRow(
    val id: String,
    val number: Int,
    val level: Level?,
    val radiusM: Int,
    val enabled: Boolean,
    val name: String? = null,
    val lat: Double? = null,
    val lon: Double? = null,
    val city: Boolean = false,
    val outlined: Boolean = false,
)

/**
 * The city search sheet.
 *
 * @property query The text in the search field.
 * @property loading True while the city list is read.
 * @property unavailable True when the city list cannot be read.
 * @property results The cities that match [query], at most [CityIndex.MAX_RESULTS].
 * @property selected The chosen city, or null.
 * @property boundaryAvailable True when the map data has the boundary of [selected].
 * @property area The area of the place. It is [CityArea.Boundary] only when [boundaryAvailable].
 * @property level The level inside the city.
 * @property saving True while the place is written.
 */
data class CityPicker(
    val query: String = "",
    val loading: Boolean = true,
    val unavailable: Boolean = false,
    val results: List<City> = emptyList(),
    val selected: City? = null,
    val boundaryAvailable: Boolean = false,
    val area: CityArea? = null,
    val level: Level = NEW_PLACE_LEVEL,
    val saving: Boolean = false,
) {
    /** True when the query is long enough to search, so "no result" is a real answer. */
    val searched: Boolean get() = CityIndex.fold(query).length >= 2

    /** The radius choices for [selected]. */
    val radiusChoicesM: List<Int> get() = selected?.let { CityAreas.choicesM(it.population) }.orEmpty()

    /** True when the place can be saved. */
    val canSave: Boolean get() = selected != null && area != null && !saving
}

/**
 * The open place editor.
 *
 * @property id The place that is changed, or null for a new place at the current location.
 * @property number The place number, or null for a new place.
 * @property level The selected level, or null to keep the shield values of an existing place.
 * @property radiusM The selected radius in metres.
 * @property enabled The switch of the place.
 * @property name The name that the user typed for the place, or null when the place has none or is new.
 *   The editor shows it in place of "Place <number>". It never shows a store ID.
 */
data class PlaceEditor(
    val id: String?,
    val number: Int?,
    val level: Level?,
    val radiusM: Int,
    val enabled: Boolean,
    val name: String? = null,
)

/**
 * The places rules screen state.
 *
 * @property placeState The state of the place trigger, for the header.
 * @property hereLevel The level that applies in the place the phone is in. Null when it is not
 *   known: with more than one switched-on place the screen does not guess which place holds the phone.
 * @property defaultLevel The level of the user outside every place, or null when it cannot be read.
 * @property places The saved places, or null when no place store is bound.
 * @property editor The open editor, or null.
 * @property saving True while a place change is written.
 * @property activeId The place that the phone is in, or null when it is not known. It is known only
 *   when the phone is inside a place and exactly one place is on.
 * @property cityPicker The open city search sheet, or null.
 */
data class PlacesRulesUiState(
    val placeState: TriggerRowState = TriggerRowState.Unknown,
    val hereLevel: Level? = null,
    val defaultLevel: Level? = null,
    val places: List<PlaceRow>? = null,
    val editor: PlaceEditor? = null,
    val saving: Boolean = false,
    val notice: PlacesNotice? = null,
    val activeId: String? = null,
    val cityPicker: CityPicker? = null,
)

/** The levels that a place can apply, in screen order. */
val PLACE_LEVELS: List<Level> = listOf(Level.WATCH, Level.GUARD, Level.LOCKDOWN)

/** The radius choices in metres, in screen order. */
val PLACE_RADII_M: List<Int> = listOf(250, 500, 1_000, 5_000)

/** The level of a new place. */
val NEW_PLACE_LEVEL: Level = Level.LOCKDOWN

/**
 * The list rows of [rules], numbered from 1 in stored order. A place that [known] holds under the
 * same ID gets its name and its centre.
 */
fun placeRows(rules: List<PlaceRule>, known: List<PlaceSummary>? = null): List<PlaceRow> {
    val byId = known?.associateBy { it.placeId }.orEmpty()
    return rules.mapIndexed { index, rule ->
        val summary = byId[rule.id]
        PlaceRow(
            id = rule.id,
            number = index + 1,
            level = rule.level,
            radiusM = rule.radiusM,
            enabled = rule.enabled,
            name = summary?.name,
            lat = summary?.lat,
            lon = summary?.lon,
            city = rule.city,
            outlined = rule.outlined,
        )
    }
}

/**
 * The state of the place trigger from its installed flag, its [reported] state and the stored [places].
 *
 * [places] is null when they cannot be read. A rule with no place switched on changes nothing, so it
 * never says "inside a place", even when the trigger condition holds. Without a trigger the rule is
 * not available, unless a place is on.
 */
fun placeState(installed: Boolean, reported: TriggerState?, places: List<PlaceRule>?): TriggerRowState = when {
    places != null && places.none { it.enabled } -> TriggerRowState.NotSetUp
    !installed && places != null -> TriggerRowState.On
    !installed -> TriggerRowState.NotAvailable
    reported == null -> TriggerRowState.Unknown
    reported.active -> TriggerRowState.Active
    else -> TriggerRowState.Waiting
}

/**
 * The level that applies inside the place the phone is in. It is known only when exactly one place
 * is on and that place applies a level. With several places on, the screen cannot tell which one
 * holds the phone, so it does not guess.
 */
fun hereLevel(places: List<PlaceRule>?): Level? =
    places?.filter { it.enabled }?.singleOrNull()?.level

/** The ID of the place that the phone is in: known only when the trigger is active and one place is on. */
fun activePlaceId(state: TriggerRowState, places: List<PlaceRule>?): String? =
    if (state == TriggerRowState.Active) places?.filter { it.enabled }?.singleOrNull()?.id else null

/** The level of the user outside every place: the device policy, else the first SIM policy. */
private fun baseLevelOf(reader: ProtectionStateReader?): Flow<Level?> = reader?.state()
    ?.map<ProtectionState, Level?> { state ->
        (state.policies.firstOrNull { it.sim.isDevice } ?: state.policies.minByOrNull { it.sim.index })?.level
    }
    ?.onStart { emit(null) }
    ?.catch { error ->
        if (error is CancellationException) throw error
        NjLog.w(TAG, "protection level not readable", error)
        emit(null)
    }
    ?: flowOf(null)

/**
 * The places rules model. It reads the installed place trigger (a Hilt set, empty until the trigger
 * module contributes), the saved places and, for the map preview, the names and centres from the
 * place reader.
 *
 * - "Add place" opens the editor for a new place. "Save" stores the current location with the
 *   chosen level and radius. A saved place opens the editor to change its level, radius or switch,
 *   or to delete it. The place trigger reads the same store, so a change applies at the next fix.
 * - The switch of a row turns a place on or off at once, without the editor.
 * - Without a place store every change says that it is not available yet.
 *
 * Places stay on this phone: the screen never prints the centre of a place. The map preview uses
 * the centres only to place the circles relative to each other.
 */
@HiltViewModel
class PlacesRulesViewModel internal constructor(
    triggers: Set<@JvmSuppressWildcards Trigger>,
    private val port: PlaceRulesPort? = null,
    reader: PlaceReader? = null,
    protection: ProtectionStateReader? = null,
    private val cityWriter: CityPlaceWriter? = null,
    private val cities: CityCatalog? = null,
    private val searchDispatcher: CoroutineDispatcher = Dispatchers.Default,
) : ViewModel() {
    @Inject
    internal constructor(
        triggers: Set<@JvmSuppressWildcards Trigger>,
        port: Optional<PlaceRulesPort>,
        reader: Optional<PlaceReader>,
        protection: Optional<ProtectionStateReader>,
        cityWriter: Optional<CityPlaceWriter>,
        cities: CityCatalog,
    ) : this(triggers, port.orElse(null), reader.orElse(null), protection.orElse(null), cityWriter.orElse(null), cities)

    private val local = MutableStateFlow(LocalState())

    private val trigger: Trigger? = triggers
        .filter { it.kind == TriggerKind.PLACE }
        .minByOrNull { it.meta.id }

    private val triggerState: Flow<TriggerState?> = trigger?.states()
        ?.map<TriggerState, TriggerState?> { it }
        ?.onStart { emit(null) }
        ?.catch { error ->
            if (error is CancellationException) throw error
            NjLog.w(TAG, "place trigger state not readable", error)
            emit(null)
        }
        ?: flowOf(null)

    private val places: Flow<List<PlaceRule>?> = port?.places
        ?.map<List<PlaceRule>, List<PlaceRule>?> { it }
        ?.onStart { emit(null) }
        ?.catch { error ->
            if (error is CancellationException) throw error
            NjLog.w(TAG, "places not readable", error)
            emit(null)
        }
        ?: flowOf(null)

    /** Names and centres for the map, or null while they load, on an error and without a reader. */
    private val known: Flow<List<PlaceSummary>?> = reader?.places()
        ?.map<List<PlaceSummary>, List<PlaceSummary>?> { it }
        ?.onStart { emit(null) }
        ?.catch { error ->
            if (error is CancellationException) throw error
            NjLog.w(TAG, "place names not readable", error)
            emit(null)
        }
        ?: flowOf(null)

    /** The trigger state, the places and their names in one value, so the screen state combines five flows. */
    private val content: Flow<Content> = combine(triggerState, places, known) { reported, rules, summaries ->
        Content(
            placeState = placeState(trigger != null, reported, rules),
            hereLevel = hereLevel(rules),
            places = rules?.let { placeRows(it, summaries) } ?: if (port != null) emptyList() else null,
            activeId = activePlaceId(placeState(trigger != null, reported, rules), rules),
        )
    }

    /** The single screen state. */
    val uiState: StateFlow<PlacesRulesUiState> = combine(content, baseLevelOf(protection), local) { content, base, local ->
        PlacesRulesUiState(
            placeState = content.placeState,
            hereLevel = content.hereLevel,
            defaultLevel = base,
            places = content.places,
            editor = local.editor,
            saving = local.saving,
            notice = local.notice,
            activeId = content.activeId,
            cityPicker = local.cityPicker,
        )
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(STOP_TIMEOUT_MS), PlacesRulesUiState())

    /** The user asked for a change that cannot be made now. Nothing changes: the screen says why. */
    fun onChangeRule() {
        local.update { it.copy(notice = PlacesNotice.NOT_AVAILABLE_YET) }
    }

    /** "Add place": opens the editor for a new place at the current location. */
    fun onAddPlace() {
        if (port == null) {
            onChangeRule()
            return
        }
        local.update {
            if (it.saving) {
                it
            } else {
                val editor = PlaceEditor(id = null, number = null, NEW_PLACE_LEVEL, PLACE_RADII_M.first(), enabled = true)
                it.copy(editor = editor)
            }
        }
    }

    /** The user tapped a saved place: opens its editor. A tap on the open place closes it. */
    fun onEditPlace(id: String) {
        val row = uiState.value.places?.firstOrNull { it.id == id } ?: return
        local.update {
            when {
                it.saving -> it
                it.editor?.id == id -> it.copy(editor = null)
                else -> it.copy(editor = PlaceEditor(row.id, row.number, row.level, row.radiusM, row.enabled, name = row.name))
            }
        }
    }

    /**
     * The user moved the switch of a place in the list: stores the new state at once. The level and
     * the radius stay as they are. A failed write gives the failed notice and changes nothing.
     */
    fun onToggleEnabled(id: String, enabled: Boolean) {
        val store = port ?: return onChangeRule()
        val row = uiState.value.places?.firstOrNull { it.id == id } ?: return
        if (local.value.saving || row.enabled == enabled) return
        local.update { it.copy(saving = true) }
        viewModelScope.launch {
            val notice = write {
                if (store.update(PlaceRule(row.id, row.level, row.radiusM, enabled))) {
                    PlacesNotice.SAVED
                } else {
                    PlacesNotice.FAILED
                }
            }
            local.update { it.copy(saving = false, notice = notice) }
        }
    }

    /** The user selected a level in the editor. */
    fun onEditorLevel(level: Level) {
        local.update { state -> state.copy(editor = state.editor?.copy(level = level)) }
    }

    /** The user selected a radius in the editor. A value off the list is ignored. */
    fun onEditorRadius(radiusM: Int) {
        if (radiusM !in PLACE_RADII_M) return
        local.update { state -> state.copy(editor = state.editor?.copy(radiusM = radiusM)) }
    }

    /** The user moved the switch of the place in the editor. */
    fun onEditorEnabled(enabled: Boolean) {
        local.update { state -> state.copy(editor = state.editor?.copy(enabled = enabled)) }
    }

    /** The user closed the editor without a change. Ignored while a change is written. */
    fun onCancelEditor() {
        local.update { if (it.saving) it else it.copy(editor = null) }
    }

    /** "Save": stores the new place or the change. The editor closes when the change is stored. */
    fun onSaveEditor() {
        val store = port ?: return onChangeRule()
        val editor = local.value.editor ?: return
        if (local.value.saving) return
        local.update { it.copy(saving = true) }
        viewModelScope.launch {
            val notice = write {
                if (editor.id == null) {
                    added(store.addHere(editor.level ?: NEW_PLACE_LEVEL, editor.radiusM))
                } else {
                    val changed = store.update(PlaceRule(editor.id, editor.level, editor.radiusM, editor.enabled))
                    if (changed) PlacesNotice.SAVED else PlacesNotice.FAILED
                }
            }
            finish(notice)
        }
    }

    /** "Delete" in the editor of a saved place. */
    fun onDeletePlace() {
        val store = port ?: return onChangeRule()
        val id = local.value.editor?.id ?: return
        if (local.value.saving) return
        local.update { it.copy(saving = true) }
        viewModelScope.launch {
            finish(write { if (store.remove(id)) PlacesNotice.DELETED else PlacesNotice.FAILED })
        }
    }

    // ----- City search.

    private var searchJob: Job? = null

    /** "Search a city": opens the search sheet and reads the offline city list. */
    fun onAddCity() {
        if (port == null || cityWriter == null || cities == null) return onChangeRule()
        if (local.value.saving) return
        local.update { it.copy(editor = null, cityPicker = CityPicker()) }
        viewModelScope.launch {
            val loaded = try {
                cities.index()
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                NjLog.w(TAG, "city list not readable", error)
                null
            }
            local.update { state ->
                state.cityPicker?.let { picker ->
                    state.copy(cityPicker = picker.copy(loading = false, unavailable = loaded == null))
                } ?: state
            }
            // A query typed while the list loaded runs now.
            if (loaded != null) local.value.cityPicker?.query?.takeIf { it.isNotBlank() }?.let(::runSearch)
        }
    }

    /** The user typed in the search field. */
    fun onCityQuery(query: String) {
        val trimmed = query.take(MAX_QUERY)
        local.update { state -> state.cityPicker?.let { state.copy(cityPicker = it.copy(query = trimmed)) } ?: state }
        runSearch(trimmed)
    }

    private fun runSearch(query: String) {
        searchJob?.cancel()
        val source = cities ?: return
        searchJob = viewModelScope.launch {
            val index = try {
                source.index()
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                return@launch
            }
            val found = withContext(searchDispatcher) { index.search(query) }
            local.update { state ->
                val picker = state.cityPicker ?: return@update state
                // A newer query replaced this one while it ran: leave the newer result alone.
                if (picker.query != query) return@update state
                val keep = picker.selected?.takeIf { it in found }
                state.copy(cityPicker = picker.copy(results = found, selected = keep, area = if (keep == null) null else picker.area))
            }
        }
    }

    /** The user chose a city of the results. The area starts at the boundary when the map data has it. */
    fun onCityPick(city: City) {
        val writer = cityWriter ?: return
        local.update { state ->
            val picker = state.cityPicker ?: return@update state
            if (picker.saving) return@update state
            val radius = CityArea.Radius(CityAreas.defaultRadiusM(city.population))
            state.copy(cityPicker = picker.copy(selected = city, boundaryAvailable = false, area = radius))
        }
        viewModelScope.launch {
            val has = try {
                writer.hasBoundary(city)
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                NjLog.w(TAG, "city boundary not readable", error)
                false
            }
            local.update { state ->
                val picker = state.cityPicker ?: return@update state
                if (picker.selected != city) return@update state
                val area = if (has && picker.area is CityArea.Radius) CityArea.Boundary else picker.area
                state.copy(cityPicker = picker.copy(boundaryAvailable = has, area = area))
            }
        }
    }

    /** The user chose the area: the boundary (when available) or a radius from the choices. */
    fun onCityArea(area: CityArea) {
        local.update { state ->
            val picker = state.cityPicker ?: return@update state
            val allowed = when (area) {
                CityArea.Boundary -> picker.boundaryAvailable
                is CityArea.Radius -> area.metres in picker.radiusChoicesM
            }
            if (!allowed || picker.saving) state else state.copy(cityPicker = picker.copy(area = area))
        }
    }

    /** The user chose the level inside the city. */
    fun onCityLevel(level: Level) {
        local.update { state -> state.cityPicker?.takeIf { !it.saving }?.let { state.copy(cityPicker = it.copy(level = level)) } ?: state }
    }

    /** The user closed the search sheet. Ignored while the place is written. */
    fun onCityCancel() {
        local.update { if (it.cityPicker?.saving == true) it else it.copy(cityPicker = null) }
        searchJob?.cancel()
    }

    /** "Save": stores the city as a place. The sheet closes when the place is stored. */
    fun onCitySave() {
        val writer = cityWriter ?: return onChangeRule()
        val picker = local.value.cityPicker ?: return
        val city = picker.selected ?: return
        val area = picker.area ?: return
        if (picker.saving || local.value.saving) return
        local.update { state -> state.copy(cityPicker = state.cityPicker?.copy(saving = true)) }
        viewModelScope.launch {
            val notice = write { added(writer.add(CityPlaceRequest(city, picker.level, area))) }
            val done = notice == PlacesNotice.SAVED
            local.update { state ->
                state.copy(
                    notice = notice,
                    cityPicker = if (done) null else state.cityPicker?.copy(saving = false),
                )
            }
        }
    }

    /** The screen showed the notice. */
    fun onNoticeShown() {
        local.update { it.copy(notice = null) }
    }

    private fun finish(notice: PlacesNotice) {
        val done = notice == PlacesNotice.SAVED || notice == PlacesNotice.DELETED
        local.update { it.copy(saving = false, notice = notice, editor = if (done) null else it.editor) }
    }

    private suspend fun write(change: suspend () -> PlacesNotice): PlacesNotice = try {
        change()
    } catch (error: CancellationException) {
        throw error
    } catch (error: Exception) {
        NjLog.w(TAG, "place change not stored", error)
        PlacesNotice.FAILED
    }

    private fun added(result: PlaceAddResult): PlacesNotice = when (result) {
        is PlaceAddResult.Saved -> PlacesNotice.SAVED
        PlaceAddResult.NoPermission -> PlacesNotice.NO_PERMISSION
        PlaceAddResult.NoLocation -> PlacesNotice.NO_LOCATION
        PlaceAddResult.Full -> PlacesNotice.FULL
        PlaceAddResult.NoBoundary -> PlacesNotice.NO_BOUNDARY
    }

    private data class Content(
        val placeState: TriggerRowState,
        val hereLevel: Level?,
        val places: List<PlaceRow>?,
        val activeId: String? = null,
    )

    private data class LocalState(
        val editor: PlaceEditor? = null,
        val saving: Boolean = false,
        val notice: PlacesNotice? = null,
        val cityPicker: CityPicker? = null,
    )

    private companion object {
        const val STOP_TIMEOUT_MS = 5_000L
        const val MAX_QUERY = 60
    }
}

private const val TAG = "PlacesRules"

/** Declares the trigger set, the place store and the place reader, so that the screen works while none is bound. */
@Module
@InstallIn(SingletonComponent::class)
internal abstract class PlacesTriggersModule {
    @Multibinds
    abstract fun triggers(): Set<Trigger>

    @BindsOptionalOf
    abstract fun placeRulesPort(): PlaceRulesPort

    @BindsOptionalOf
    abstract fun placeReader(): PlaceReader

    @BindsOptionalOf
    abstract fun cityPlaceWriter(): CityPlaceWriter
}
