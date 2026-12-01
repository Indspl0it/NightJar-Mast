package dev.nightjar.mast.research.livelog.data

import dagger.BindsOptionalOf
import dagger.Module
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import dev.nightjar.mast.core.api.event.EventBus
import dev.nightjar.mast.core.api.event.EventType
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.merge
import nightjar.contract.v1.NormalizedEvent
import java.util.Optional
import javax.inject.Inject

/**
 * Every stream of the console in one flow: the raw bridge streams and the normalized events.
 *
 * Each part is an optional binding. When neither is in the build, [available] is false and the
 * console says "Not available yet".
 */
class ConsoleSources @Inject constructor(
    private val raw: Optional<RawConsoleStream>,
    private val bus: Optional<EventBus>,
    private val slicer: Optional<CaptureSlicer>,
) {
    /** True when at least one stream is in the build. */
    val available: Boolean get() = raw.isPresent || bus.isPresent

    /** True when "Save last 5 minutes" can work. */
    val canSlice: Boolean get() = slicer.isPresent

    /** Every line, as it arrives. [nowMs] stamps the normalized events with the arrival time. */
    fun lines(nowMs: () -> Long = System::currentTimeMillis): Flow<RawConsoleLine> {
        val parts = buildList {
            if (raw.isPresent) add(raw.get().lines())
            if (bus.isPresent) add(bus.get().events().map { eventLine(it, nowMs()) })
        }
        return if (parts.isEmpty()) emptyFlow() else merge(*parts.toTypedArray())
    }

    /** Saves the last [minutes] minutes, or [SliceResult.Failed] when no capture controller is in the build. */
    suspend fun saveLast(minutes: Int): SliceResult =
        if (slicer.isPresent) slicer.get().saveLast(minutes) else SliceResult.Failed(SliceFailure.NO_CONTROLLER)

    companion object {
        /** One console line for a normalized event: its type, backend and sequence number. */
        fun eventLine(event: NormalizedEvent, atMs: Long): RawConsoleLine {
            val type = EventType.of(event)?.name?.lowercase() ?: "event"
            val backend = event.backend.ifBlank { "?" }
            return RawConsoleLine(
                atMs = atMs,
                sim = event.sim,
                source = ConsoleSource.EVENT,
                text = "$type · $backend · seq ${event.seq}",
            )
        }
    }
}

/** The console streams. Until the bridge client binds them, the console says "Not available yet". */
@Module
@InstallIn(SingletonComponent::class)
internal abstract class ConsoleSourcesModule {
    @BindsOptionalOf
    abstract fun raw(): RawConsoleStream

    @BindsOptionalOf
    abstract fun bus(): EventBus

    @BindsOptionalOf
    abstract fun slicer(): CaptureSlicer
}
