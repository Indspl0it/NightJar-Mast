package dev.nightjar.mast.recorder.budget

import dev.nightjar.mast.core.api.service.platform.Clock
import dev.nightjar.mast.core.api.service.platform.PreferenceStore
import dev.nightjar.mast.recorder.runtime.RecorderComponent
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.util.concurrent.atomic.AtomicLong
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.time.Duration

/**
 * The storage use of some recorder tables.
 *
 * @property bytes the bytes that the rows use.
 * @property oldestMs the time of the oldest row, or null when the tables are empty.
 */
data class StorageUsage(val bytes: Long, val oldestMs: Long?)

/** The recorder's view of the store's storage. The app binds it to the store. */
interface RecorderStorage {
    /** The storage use of [tables] together, pinned rows included. */
    suspend fun usage(tables: List<String>): StorageUsage

    /**
     * Emits once after the observer of [tables] is registered, then when rows of [tables] were
     * written or deleted. The default never emits, so only the checks at start and on request run.
     */
    fun changes(tables: List<String>): Flow<Unit> = emptyFlow()

    /**
     * Deletes the oldest rows of [tables] that are not inside a pin, oldest first over all the
     * tables, until about [bytesToFree] bytes are free. Returns the bytes freed.
     */
    suspend fun deleteOldestUnpinned(tables: List<String>, bytesToFree: Long): Long

    /**
     * The bytes of the pinned data of all recorder tables: rows inside a pin or that belong to an
     * incident, events pinned to an incident, and the raw frames of incident snapshots.
     */
    suspend fun pinnedBytes(): Long
}

/**
 * The Keep history state of one category, for the Settings screen.
 *
 * @property bytesUsed the bytes that the category uses, or null when it could not be read.
 * @property capBytes the size cap.
 * @property retention how long rows of the category stay.
 * @property oldestRowMs the time of the oldest row, or null when there is none or it is not known.
 */
data class CategoryState(
    val category: RecorderCategory,
    val bytesUsed: Long?,
    val capBytes: Long,
    val retention: Duration,
    val oldestRowMs: Long?,
)

/**
 * The Keep history state of all categories.
 *
 * @property updatedMs the wall-clock time of the last refresh, or null before the first one.
 * @property pinnedBytes the bytes of the pinned data, which is never trimmed automatically, or
 *   null when it could not be read.
 */
data class KeepHistoryState(
    val categories: List<CategoryState>,
    val updatedMs: Long?,
    val pinnedBytes: Long? = null,
) {
    /**
     * True when the pinned data is above [RecorderBudget.PINNED_WARNING_BYTES] (200 MB). A size
     * that is not known gives no warning.
     */
    val pinnedOverLimit: Boolean
        get() = (pinnedBytes ?: 0L) > RecorderBudget.PINNED_WARNING_BYTES

    companion object {
        /** The state before the first refresh: nothing is known. */
        val UNKNOWN: KeepHistoryState = KeepHistoryState(emptyList(), updatedMs = null)
    }
}

/**
 * Keeps the recorder under its storage caps and publishes the Keep history state.
 *
 * - At start each category above its cap loses its oldest unpinned rows until it uses at most
 *   [TRIM_TARGET_PERCENT] % of the cap. After that each category keeps a running byte count (the
 *   size read last, plus [ESTIMATED_BYTES_PER_CHANGE] for each write signal). When the count
 *   crosses the cap, the real size is read and the category is trimmed, and the count starts again
 *   from the real size. Pinned rows are never deleted. There is no timer: with no writes, nothing
 *   runs.
 * - [state] gives, per category, the bytes used, the cap, the retention window and the oldest
 *   row, and the bytes of the pinned data. It refreshes at most once per [MIN_REFRESH_MS] (1 min).
 *
 * The data stays on the phone.
 */
@Singleton
class RecorderBudget @Inject constructor(
    private val storage: RecorderStorage,
    private val preferences: PreferenceStore,
    private val clock: Clock,
) : RecorderComponent {
    override val name: String = "recorder_budget"

    private val mutex = Mutex()
    private val mutableState = MutableStateFlow(KeepHistoryState.UNKNOWN)
    private var lastRefreshElapsedNs: Long? = null
    private val failureCount = AtomicLong(0L)
    private val freedBytes = AtomicLong(0L)

    /** The Keep history state. */
    val state: StateFlow<KeepHistoryState> = mutableState.asStateFlow()

    /** Storage reads or deletes that failed. */
    val failures: Long get() = failureCount.get()

    /** Bytes freed by the budget check since start. */
    val freed: Long get() = freedBytes.get()

    override suspend fun run() {
        check()
        coroutineScope {
            for (category in RecorderCategory.entries) {
                launch {
                    // The running byte count of the category: the size read last, and a rough size
                    // for each write since. Null until the first real read.
                    var estimate: Long? = null
                    storage.changes(category.tables).collect {
                        // The first item comes once the observer is registered: it covers a write
                        // between the check above and the registration, so it reads the real size.
                        val running = estimate?.plus(ESTIMATED_BYTES_PER_CHANGE)
                        estimate = if (running == null || running > category.capBytes) {
                            // The count crossed the cap: read the real size and trim. No timer.
                            trimCategory(category) ?: running
                        } else {
                            running
                        }
                    }
                }
            }
        }
    }

    /** Trims one category and refreshes the state. Returns the size after the trim, or null when it is not known. */
    private suspend fun trimCategory(category: RecorderCategory): Long? = mutex.withLock {
        val after = trim(category)
        refreshLocked()
        after
    }

    /** Runs the budget check once and refreshes the state. */
    suspend fun check() {
        mutex.withLock {
            for (category in RecorderCategory.entries) trim(category)
            refreshLocked()
        }
    }

    /**
     * Refreshes [state] when the last refresh is at least [MIN_REFRESH_MS] old. Returns false when
     * the refresh was skipped.
     */
    suspend fun refresh(): Boolean = mutex.withLock {
        val last = lastRefreshElapsedNs
        if (last != null && clock.elapsedNs() - last < MIN_REFRESH_MS * NS_PER_MS) return@withLock false
        refreshLocked()
        true
    }

    /** Reads the real size of [category] and trims it above its cap. Returns the size after, or null when unknown. */
    private suspend fun trim(category: RecorderCategory): Long? {
        val usage = safely { storage.usage(category.tables) } ?: return null
        if (usage.bytes <= category.capBytes) return usage.bytes
        val target = category.capBytes / PERCENT * TRIM_TARGET_PERCENT
        val freed = safely { storage.deleteOldestUnpinned(category.tables, usage.bytes - target) } ?: return usage.bytes
        freedBytes.addAndGet(freed.coerceAtLeast(0L))
        return (usage.bytes - freed.coerceAtLeast(0L)).coerceAtLeast(0L)
    }

    private suspend fun refreshLocked() {
        val rawDays = safely { preferences.get(KeepHistoryPrefs.RAW_DAYS).first() }
            ?: KeepHistoryPrefs.DEFAULT_RAW_DAYS
        val rollupDays = safely { preferences.get(KeepHistoryPrefs.ROLLUP_DAYS).first() }
            ?: KeepHistoryPrefs.DEFAULT_ROLLUP_DAYS
        val categories = RecorderCategory.entries.map { category ->
            val usage = safely { storage.usage(category.tables) }
            CategoryState(
                category = category,
                bytesUsed = usage?.bytes,
                capBytes = category.capBytes,
                retention = category.window(rawDays, rollupDays),
                oldestRowMs = usage?.oldestMs,
            )
        }
        val pinned = safely { storage.pinnedBytes() }?.coerceAtLeast(0L)
        lastRefreshElapsedNs = clock.elapsedNs()
        mutableState.value = KeepHistoryState(categories, updatedMs = clock.wallMs(), pinnedBytes = pinned)
    }

    private suspend fun <T> safely(block: suspend () -> T): T? = try {
        block()
    } catch (e: CancellationException) {
        throw e
    } catch (@Suppress("TooGenericExceptionCaught") e: Exception) {
        failureCount.incrementAndGet()
        null
    }

    companion object {
        /**
         * The rough size that one write signal adds to the running byte count of a category: 16 KiB.
         * A signal can stand for many rows, so it is on the high side. A wrong guess only moves the
         * time of the next real read: the real size is read at each trim.
         */
        const val ESTIMATED_BYTES_PER_CHANGE: Long = 16L * 1024

        /** The state refreshes at most once a minute. */
        const val MIN_REFRESH_MS: Long = 60_000L

        /** A category over its cap is trimmed to this share of the cap. */
        const val TRIM_TARGET_PERCENT: Long = 90L

        /** Above this size of pinned data (200 MB), Health shows a warning. */
        const val PINNED_WARNING_BYTES: Long = 200_000_000L

        private const val PERCENT: Long = 100L
        private const val NS_PER_MS: Long = 1_000_000L
    }
}
