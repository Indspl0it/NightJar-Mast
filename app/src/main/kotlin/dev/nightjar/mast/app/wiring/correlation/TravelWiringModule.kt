package dev.nightjar.mast.app.wiring.correlation

import android.content.Context
import android.os.SystemClock
import dagger.BindsOptionalOf
import dagger.Lazy
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.android.qualifiers.ApplicationContext
import dagger.hilt.components.SingletonComponent
import dagger.multibindings.IntoSet
import dev.nightjar.mast.app.wiring.resume.ResumeSignal
import dev.nightjar.mast.app.wiring.startup.AppStartScope
import dev.nightjar.mast.app.wiring.startup.AppStartTask
import dev.nightjar.mast.context.gates.ExtraGate
import dev.nightjar.mast.context.state.ContextRecords
import dev.nightjar.mast.context.travel.ArrivalGate
import dev.nightjar.mast.context.travel.ArrivalPlaceNamer
import dev.nightjar.mast.context.travel.ArrivalTimeline
import dev.nightjar.mast.context.travel.OnBoardGate
import dev.nightjar.mast.context.travel.TravelContext
import dev.nightjar.mast.context.twog.OwnPositionSource
import dev.nightjar.mast.core.api.event.EventBus
import dev.nightjar.mast.core.api.security.NjLog
import dev.nightjar.mast.core.api.store.ArrivalStore
import dev.nightjar.mast.store.api.LocationDao
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import java.util.Optional
import javax.inject.Singleton

/**
 * Wires the travel context: it follows the event bus, and its arrival and on-board gates join the
 * gate checks as `ExtraGate` contributions.
 *
 * The position source is optional. Without it, only a new country code opens the arrival gate.
 * Each arrival goes to the arrival store as an "Arrived" row of the timeline, with the country name
 * that the phone reports for its serving network, or the country code when it reports none.
 */
@Module
@InstallIn(SingletonComponent::class)
abstract class TravelWiringModule {

    @BindsOptionalOf
    abstract fun optionalPositions(): OwnPositionSource

    companion object {
        private const val TAG = "NightJarTravel"

        /** The most often that bus events refresh the travel state: a debounce, not a poll. */
        private const val MIN_REFRESH_SPACING_MS = 10_000L

        @Provides
        @Singleton
        fun arrivalTimeline(
            store: ArrivalStore,
            resume: ResumeSignal,
            @AppStartScope scope: CoroutineScope,
        ): ArrivalTimeline {
            val timeline = StoreArrivalTimeline(store)
            // A parked entry is written at the next resume event (the first value runs at once).
            scope.launch { resume.generation.collect { timeline.flushParked() } }
            return timeline
        }

        @Provides
        @Singleton
        fun arrivalPlaceNamer(@ApplicationContext context: Context): ArrivalPlaceNamer =
            TelephonyArrivalPlaceNamer(context)

        @Provides
        @Singleton
        fun travelContext(
            records: ContextRecords,
            positions: Optional<OwnPositionSource>,
            timeline: ArrivalTimeline,
            places: ArrivalPlaceNamer,
        ): TravelContext = TravelContext(
            records = records,
            positions = positions.orElse(null),
            timeline = timeline,
            places = places,
            wallMs = { System.currentTimeMillis() },
        )

        @Provides
        @IntoSet
        fun arrivalGate(travel: TravelContext): ExtraGate = ArrivalGate(travel)

        @Provides
        @IntoSet
        fun onBoardGate(travel: TravelContext): ExtraGate = OnBoardGate(travel)

        @Provides
        @IntoSet
        fun travelTask(
            travel: Lazy<TravelContext>,
            bus: Lazy<EventBus>,
            locations: Lazy<LocationDao>,
            resume: ResumeSignal,
        ): AppStartTask = object : AppStartTask {
            override val name: String = "travel"

            // Before the correlator, so the gates know the travel state when findings arrive.
            override val order: Int = CorrelationWiringModule.CORRELATOR_ORDER - 10

            override fun start() {
                val context = travel.get()
                val scope = CoroutineScope(
                    SupervisorJob() + Dispatchers.Default + CoroutineExceptionHandler { _, error ->
                        NjLog.e(TAG, "A travel job failed.", error)
                    },
                )
                scope.launch {
                    bus.get().events().collect { event ->
                        try {
                            context.onEvent(event)
                        } catch (e: CancellationException) {
                            throw e
                        } catch (@Suppress("TooGenericExceptionCaught") e: Exception) {
                            NjLog.w(TAG, "Skipped one event.", e)
                        }
                    }
                }
                // The refresh runs at events, never on a timer: a new own position fix (the waiting
                // distance checks need it), the app events, and the bus events (at most one in
                // [MIN_REFRESH_SPACING_MS]) that move the serving network or the border state.
                val refresh: suspend () -> Unit = {
                    try {
                        context.refresh(SystemClock.elapsedRealtimeNanos())
                    } catch (e: CancellationException) {
                        throw e
                    } catch (@Suppress("TooGenericExceptionCaught") e: Exception) {
                        NjLog.w(TAG, "Travel refresh failed.", e)
                    }
                }
                scope.launch { locations.get().observeLatestFix().collect { refresh() } }
                scope.launch { resume.generation.collect { refresh() } }
                scope.launch {
                    var lastMs = Long.MIN_VALUE
                    bus.get().events().collect {
                        val now = SystemClock.elapsedRealtime()
                        if (lastMs == Long.MIN_VALUE || now - lastMs >= MIN_REFRESH_SPACING_MS) {
                            lastMs = now
                            refresh()
                        }
                    }
                }
            }
        }
    }
}
