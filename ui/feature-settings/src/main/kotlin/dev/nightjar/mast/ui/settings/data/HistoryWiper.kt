package dev.nightjar.mast.ui.settings.data

import dev.nightjar.mast.core.api.service.platform.Clock
import dev.nightjar.mast.core.api.store.DownloadLogStore
import dev.nightjar.mast.core.api.store.EventStore
import dev.nightjar.mast.core.api.store.SampleStore
import kotlinx.coroutines.CancellationException
import java.util.Optional
import javax.inject.Inject

/** The result of a wipe. */
sealed interface WipeResult {
    /** [removed] items are gone. */
    data class Done(val removed: Int) : WipeResult

    /** At least one store failed. [removed] items from the other stores are gone. */
    data class Partial(val removed: Int) : WipeResult

    /** No store is in this build. Nothing changed. */
    data object NotAvailable : WipeResult
}

/** Removes the stored history. */
interface HistoryWiper {
    /** True when at least one store can be wiped. */
    val available: Boolean

    /** Removes everything older than now. Incident evidence stays. */
    suspend fun wipe(): WipeResult
}

/**
 * [HistoryWiper] over the stores of `:core:api`. Each store is an optional binding, so a build
 * without a store wipes the others. The event store keeps the evidence of incidents.
 */
internal class StoreHistoryWiper @Inject constructor(
    private val events: Optional<EventStore>,
    private val samples: Optional<SampleStore>,
    private val downloads: Optional<DownloadLogStore>,
    private val clock: Optional<Clock>,
) : HistoryWiper {
    override val available: Boolean
        get() = events.isPresent || samples.isPresent || downloads.isPresent

    override suspend fun wipe(): WipeResult {
        if (!available) return WipeResult.NotAvailable
        val now = if (clock.isPresent) clock.get().wallMs() else System.currentTimeMillis()
        val cutoff = now.saturatingPlusOne()
        var removed = 0
        var failed = false
        val jobs: List<suspend () -> Int> = listOfNotNull(
            events.orElse(null)?.let { store -> suspend { store.purgeBefore(cutoff) } },
            samples.orElse(null)?.let { store -> suspend { store.purgeBefore(cutoff) } },
            downloads.orElse(null)?.let { store -> suspend { store.purgeBefore(cutoff) } },
        )
        for (job in jobs) {
            try {
                removed = removed.saturatingAdd(job().coerceAtLeast(0))
            } catch (error: CancellationException) {
                throw error
            } catch (_: Exception) {
                failed = true
            }
        }
        return if (failed) WipeResult.Partial(removed) else WipeResult.Done(removed)
    }

    private fun Long.saturatingPlusOne(): Long = if (this == Long.MAX_VALUE) this else this + 1

    private fun Int.saturatingAdd(other: Int): Int {
        val sum = toLong() + other
        return if (sum > Int.MAX_VALUE) Int.MAX_VALUE else sum.toInt()
    }
}
