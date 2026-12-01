package dev.nightjar.mast.ui.health.state.bootgap

import dagger.BindsOptionalOf
import dagger.Module
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import dev.nightjar.mast.core.api.event.EventType
import dev.nightjar.mast.core.api.read.TimeSpan
import dev.nightjar.mast.core.api.store.EventQuery
import dev.nightjar.mast.core.api.store.EventStore
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import nightjar.contract.v1.MonitoringGap
import nightjar.contract.v1.NormalizedEvent
import java.time.Clock
import java.util.Optional
import javax.inject.Inject

/**
 * The boot gaps from [events]: the time from power-on to the start of monitoring after a restart,
 * as wall-clock spans, oldest first. The gap ends are monotonic times, so each one converts to wall
 * time through the time pair of its own event. An event with a bad time pair or a gap that ends
 * before it starts is dropped. Spans that overlap are merged.
 */
fun bootGaps(events: List<NormalizedEvent>): List<TimeSpan> {
    val spans = events.mapNotNull { event ->
        val gap = event.monitoring_gap ?: return@mapNotNull null
        if (gap.reason != MonitoringGap.Reason.REASON_BOOT_GAP) return@mapNotNull null
        if (event.ts_wall_ms <= 0 || gap.end_elapsed_ns < gap.start_elapsed_ns || gap.start_elapsed_ns < 0) {
            return@mapNotNull null
        }
        val start = wallOf(event, gap.start_elapsed_ns) ?: return@mapNotNull null
        val end = wallOf(event, gap.end_elapsed_ns) ?: return@mapNotNull null
        if (start < 0 || end < start) null else TimeSpan(start, end)
    }.sortedBy { it.startMs }
    val merged = mutableListOf<TimeSpan>()
    for (span in spans) {
        val last = merged.lastOrNull()
        if (last != null && span.startMs <= last.endMs) {
            merged[merged.lastIndex] = TimeSpan(last.startMs, maxOf(last.endMs, span.endMs))
        } else {
            merged += span
        }
    }
    return merged
}

private fun wallOf(event: NormalizedEvent, elapsedNs: Long): Long? {
    val deltaNs = elapsedNs - event.ts_elapsed_ns
    val deltaMs = deltaNs / NANOS_PER_MILLI
    if (deltaMs > MAX_SKEW_MS || deltaMs < -MAX_SKEW_MS) return null
    return event.ts_wall_ms + deltaMs
}

/**
 * Reads the boot gaps of the last 7 days from the event store, when a module binds it. It emits an
 * empty list when no store is bound or the store fails, so the chart never invents a gap.
 */
class BootGapReader internal constructor(private val store: EventStore?, private val clock: Clock) {
    @Inject
    internal constructor(store: Optional<EventStore>) : this(store.orElse(null), Clock.systemUTC())

    /** The boot gaps, oldest first. */
    val gaps: Flow<List<TimeSpan>> = if (store == null) {
        flowOf(emptyList())
    } else {
        flow {
            val now = clock.millis()
            val events = try {
                store.query(
                    EventQuery(
                        fromWallMs = (now - WINDOW_MS).coerceAtLeast(0),
                        toWallMs = now,
                        types = setOf(EventType.MONITORING_GAP),
                        limit = QUERY_LIMIT,
                    ),
                )
            } catch (error: CancellationException) {
                throw error
            } catch (_: Exception) {
                emptyList()
            }
            emit(bootGaps(events))
        }
    }

    private companion object {
        const val WINDOW_MS = 8L * 24 * 60 * 60 * 1000
        const val QUERY_LIMIT = 1_000
    }
}

/** Declares the optional event store for the boot gaps. */
@Module
@InstallIn(SingletonComponent::class)
internal abstract class BootGapSourcesModule {
    @BindsOptionalOf
    abstract fun eventStore(): EventStore
}

private const val NANOS_PER_MILLI = 1_000_000L
private const val MAX_SKEW_MS = 30L * 24 * 60 * 60 * 1000
