package dev.nightjar.mast.ui.status.vm

import android.content.Context
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import dev.nightjar.mast.core.api.model.entity.CellSample
import dev.nightjar.mast.core.api.read.CheckDetailReader
import dev.nightjar.mast.core.api.read.CheckKind
import dev.nightjar.mast.core.api.read.DetectorState
import dev.nightjar.mast.core.api.read.HealthFeed
import dev.nightjar.mast.core.api.read.HealthStatus
import dev.nightjar.mast.core.api.read.JournalReadModel
import dev.nightjar.mast.core.api.read.ProtectionStateReader
import dev.nightjar.mast.core.api.read.RadioLive
import dev.nightjar.mast.core.api.read.RadioLiveFeed
import dev.nightjar.mast.core.api.read.StatusSummary
import dev.nightjar.mast.core.api.read.TimeSpan
import dev.nightjar.mast.core.api.read.TimelineDay
import dev.nightjar.mast.core.api.read.TimelineReader
import dev.nightjar.mast.core.api.read.VerdictFeed
import dev.nightjar.mast.core.api.ui.StateSlotProvider
import dev.nightjar.mast.core.api.ui.UiContribution
import dev.nightjar.mast.dal.api.plugin.SimSlot
import dev.nightjar.mast.ui.status.state.lockdown.LockdownRules
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.util.Optional
import javax.inject.Inject
import kotlin.coroutines.cancellation.CancellationException
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onStart
import kotlinx.coroutines.flow.stateIn

/**
 * Tells the Status and SIM screens whether the modem logs of this phone are encrypted. Then the
 * cipher of a SIM is out of sight, and the screens say so as a neutral fact. The app binds it from the
 * matched device profile.
 */
fun interface StatusModemLogsSource {
    /** True while the modem logs of this phone are encrypted. */
    fun encrypted(): Flow<Boolean>
}

/**
 * The Status screen model. It reads the verdict, the last 7 days, the health feed, the live radio of each
 * SIM, the journal (the Guard row), the check detail (a family with all detectors off) and the lockdown
 * state. A source that is not bound reads as no data: the screen then shows what it can and never reads
 * as all clear without a verdict source.
 *
 * The monitoring state comes from the health feed only.
 */
@OptIn(ExperimentalCoroutinesApi::class)
@HiltViewModel
class StatusViewModel internal constructor(
    private val verdicts: VerdictFeed?,
    private val timeline: TimelineReader?,
    private val healthFeed: HealthFeed?,
    private val radio: RadioLiveFeed?,
    val slotProviders: List<StateSlotProvider>,
    val contributions: List<UiContribution>,
    private val clock: () -> Long,
    private val zone: () -> ZoneId,
    private val ticks: Flow<Long> = clockTicks(clock),
    private val journal: JournalReadModel? = null,
    private val details: CheckDetailReader? = null,
    private val protection: ProtectionStateReader? = null,
    private val modemLogs: StatusModemLogsSource? = null,
) : ViewModel() {
    @Inject
    @Suppress("LongParameterList")
    constructor(
        verdicts: Optional<VerdictFeed>,
        timeline: Optional<TimelineReader>,
        healthFeed: Optional<HealthFeed>,
        radio: Optional<RadioLiveFeed>,
        journal: Optional<JournalReadModel>,
        details: Optional<CheckDetailReader>,
        protection: Optional<ProtectionStateReader>,
        modemLogs: Optional<StatusModemLogsSource>,
        slotProviders: Set<@JvmSuppressWildcards StateSlotProvider>,
        contributions: Set<@JvmSuppressWildcards UiContribution>,
        @ApplicationContext context: Context,
    ) : this(
        verdicts = verdicts.orElse(null),
        timeline = timeline.orElse(null),
        healthFeed = healthFeed.orElse(null),
        radio = radio.orElse(null),
        slotProviders = slotProviders.sortedWith(StateSlotProvider.HIGHEST_FIRST),
        contributions = contributions.sortedWith(compareBy<UiContribution> { it.order }.thenBy { it.meta.id }),
        clock = System::currentTimeMillis,
        zone = ZoneId::systemDefault,
        ticks = clockTicks(System::currentTimeMillis, DateChanges.of(context)),
        journal = journal.orElse(null),
        details = details.orElse(null),
        protection = protection.orElse(null),
        modemLogs = modemLogs.orElse(null),
    )

    val uiState: StateFlow<StatusUiState> = buildState().stateIn(
        scope = viewModelScope,
        started = SharingStarted.WhileSubscribed(STOP_TIMEOUT_MS),
        initialValue = StatusUiState.Loading,
    )

    private fun buildState(): Flow<StatusUiState> {
        val health: Flow<HealthStatus?> =
            healthFeed?.health()?.map<HealthStatus, HealthStatus?> { it }?.safeWithStart(null) ?: flowOf(null)
        val feed = verdicts ?: return health.map { StatusUiState.Unavailable(StatusRules.healthLine(null, it)) }
        val now: Flow<Long> = ticks.distinctUntilChanged()
        val days: Flow<DayKey> = now
            .map { t ->
                val zoneId = zone()
                DayKey(LocalDate.ofInstant(Instant.ofEpochMilli(t), zoneId), zoneId)
            }
            .distinctUntilChanged()
        val summary = feed.status().map<StatusSummary, StatusSummary?> { it }.safe(null)
        val parts: Flow<Parts> = days.flatMapLatest { key -> partsOf(key, health) }
        val radios: Flow<Map<SimSlot, SimRadio>> =
            summary.map { s -> s?.sims?.map { it.sim }?.filter { !it.isDevice }.orEmpty() }
                .distinctUntilChanged()
                .flatMapLatest { sims -> radioFlow(sims) }
        val base = combine(summary, parts, radios, now) { s, p, r, _ -> Base(s, p, r) }
        val extras = combine(guardFlow(), offFlow(), lockdownFlow(), logsEncryptedFlow()) { g, o, l, m -> Extras(g, o, l, m) }
        return combine(base, extras) { b, e ->
            val s = b.summary
            if (s == null) {
                StatusUiState.Unavailable(StatusRules.healthLine(null, b.parts.health))
            } else {
                val at = clock()
                StatusRules.build(
                    summary = s,
                    week = StatusRules.week(b.parts.days, at, b.parts.key.date),
                    health = b.parts.health,
                    radio = b.radio,
                    guard = e.guard,
                    off = e.off,
                    todayDate = b.parts.key.date,
                    nowMs = at,
                    lockdown = e.lockdown,
                    modemLogsEncrypted = e.logsEncrypted,
                )
            }
        }
    }

    private fun partsOf(key: DayKey, health: Flow<HealthStatus?>): Flow<Parts> {
        val dates = (0 until WEEK_DAYS).map { key.date.minusDays(it.toLong()) }
        val dayFlows: List<Flow<TimelineDay?>> = dates.map { date ->
            timeline?.day(date)?.map<TimelineDay, TimelineDay?> { it }?.safeWithStart(null) ?: flowOf(null)
        }
        return combine(combine(dayFlows) { items -> dates.zip(items.toList()) }, health) { week, h ->
            Parts(key, week, h)
        }
    }

    private data class DayKey(val date: LocalDate, val zone: ZoneId)

    private fun radioFlow(sims: List<SimSlot>): Flow<Map<SimSlot, SimRadio>> {
        val feed = radio ?: return flowOf(emptyMap())
        if (sims.isEmpty()) return flowOf(emptyMap())
        val now = clock()
        val span = TimeSpan(maxOf(0L, now - HOUR_MS), maxOf(0L, now))
        val flows = sims.map { sim ->
            val live: Flow<RadioLive?> = feed.live(sim).map<RadioLive, RadioLive?> { it }.safeWithStart(null)
            val history: Flow<List<CellSample>> = feed.signalHistory(sim, span).safeWithStart(emptyList())
            combine(live, history) { l, samples -> sim to StatusRules.radioOf(l, samples, clock()) }
        }
        return combine(flows) { pairs -> pairs.toMap() }
    }

    private fun guardFlow(): Flow<GuardLine?> {
        val model = journal ?: return flowOf(null)
        return combine(model.appliedNow(), model.allowedNow()) { applied, allowed ->
            GuardRules.guardOf(applied, allowed)
        }.map<GuardLine, GuardLine?> { it }.safeWithStart(null)
    }

    private fun offFlow(): Flow<Set<CheckKind>> {
        val reader = details ?: return flowOf(emptySet())
        val flows = CheckKind.entries.map { kind ->
            reader.check(kind)
                .map { detail ->
                    kind to (detail.detectors.isNotEmpty() && detail.detectors.all { it.state == DetectorState.OFF })
                }
                .safeWithStart(kind to false)
        }
        return combine(flows) { pairs -> pairs.filter { it.second }.map { it.first }.toSet() }
    }

    private fun lockdownFlow(): Flow<Boolean> {
        val reader = protection ?: return flowOf(false)
        return reader.state().map { LockdownRules.until(it) != null }.safeWithStart(false).distinctUntilChanged()
    }

    private class Base(val summary: StatusSummary?, val parts: Parts, val radio: Map<SimSlot, SimRadio>)

    /** True while the modem logs are encrypted. False until the source answers, and when it fails. */
    private fun logsEncryptedFlow(): Flow<Boolean> =
        (modemLogs?.encrypted() ?: flowOf(false)).safeWithStart(false).distinctUntilChanged()

    private class Extras(val guard: GuardLine?, val off: Set<CheckKind>, val lockdown: Boolean, val logsEncrypted: Boolean)

    private class Parts(
        val key: DayKey,
        val days: List<Pair<LocalDate, TimelineDay?>>,
        val health: HealthStatus?,
    )

    internal companion object {
        const val STOP_TIMEOUT_MS = 5_000L
        const val WEEK_DAYS = 7
        const val HOUR_MS = 60L * 60 * 1000

        /** One value when the screen starts and one at every change of the day or the time zone. */
        fun clockTicks(clock: () -> Long, changes: Flow<Unit> = emptyFlow()): Flow<Long> = flow {
            emit(clock())
            changes.collect { emit(clock()) }
        }

        fun <T> Flow<T>.safe(fallback: T): Flow<T> = catch { e ->
            if (e is CancellationException) throw e
            emit(fallback)
        }

        fun <T> Flow<T>.safeWithStart(fallback: T): Flow<T> = safe(fallback).onStart { emit(fallback) }
    }
}
