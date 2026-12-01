package dev.nightjar.mast.app.wiring.towers

import dev.nightjar.mast.correlation.group.PositionFix
import dev.nightjar.mast.correlation.group.ServingFixSource
import dev.nightjar.mast.store.api.CellSightingRow
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/**
 * The fixes that this phone took while a cell served it, for the incident location and the 5G
 * site grouping of the correlator. They are the serving sightings with a position that the cell
 * position step stores from own fixes.
 *
 * - Only the last [windowMs] count, newest first, at most [limit].
 * - The correlator calls this on its worker thread and needs an answer in bounded time: a read
 *   that takes longer than [timeoutMs], or fails, gives no fixes. On the main thread it never
 *   reads and gives no fixes.
 */
class SightingServingFixSource(
    private val read: suspend (cellKey: String, fromMs: Long, toMs: Long) -> List<CellSightingRow>,
    private val io: CoroutineDispatcher,
    private val wallMs: () -> Long,
    private val onMainThread: () -> Boolean,
    private val windowMs: Long = DEFAULT_WINDOW_MS,
    private val limit: Int = DEFAULT_LIMIT,
    private val timeoutMs: Long = DEFAULT_TIMEOUT_MS,
) : ServingFixSource {

    override fun fixesWhileServing(cellKey: String): List<PositionFix> {
        if (onMainThread()) return emptyList()
        val now = wallMs()
        val rows = try {
            runBlocking {
                withTimeoutOrNull(timeoutMs) {
                    withContext(io) { read(cellKey, (now - windowMs).coerceAtLeast(0L), now + 1) }
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            null
        } ?: return emptyList()
        return fixesOf(rows, limit)
    }

    internal companion object {
        const val DEFAULT_WINDOW_MS: Long = 28L * 24 * 3_600_000L
        const val DEFAULT_LIMIT: Int = 32
        const val DEFAULT_TIMEOUT_MS: Long = 500L

        /** The serving sightings of [rows] with a valid position, newest first, at most [limit]. */
        fun fixesOf(rows: List<CellSightingRow>, limit: Int): List<PositionFix> = rows
            .asSequence()
            .filter { it.role == CellPositionEstimator.ROLE_SERVING }
            .filter { row ->
                val lat = row.lat
                val lon = row.lon
                lat != null && lon != null && lat in -90.0..90.0 && lon in -180.0..180.0
            }
            .sortedByDescending { it.tsMs }
            .take(limit)
            .mapNotNull { row ->
                val lat = row.lat ?: return@mapNotNull null
                val lon = row.lon ?: return@mapNotNull null
                PositionFix(latitudeDeg = lat, longitudeDeg = lon, accuracyM = row.accM?.takeIf { it.isFinite() && it >= 0.0 })
            }
            .toList()
    }
}
