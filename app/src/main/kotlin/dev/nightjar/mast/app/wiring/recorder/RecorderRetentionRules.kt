package dev.nightjar.mast.app.wiring.recorder

import dev.nightjar.mast.core.api.service.platform.PreferenceStore
import dev.nightjar.mast.recorder.budget.KeepHistoryPrefs
import dev.nightjar.mast.recorder.budget.RecorderRetention
import dev.nightjar.mast.recorder.budget.RecorderRetentionRule
import dev.nightjar.mast.store.api.RetentionRule
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import javax.inject.Inject
import javax.inject.Singleton

/**
 * The Keep history choices that the recorder retention rules use, kept in memory so the store's
 * retention job can read them without suspending.
 *
 * For a stored value that is not a choice, the default applies (7 days raw, 90 days rollups). A
 * worker that starts in a fresh process calls [ensureLoaded] first, so its first run uses the
 * saved choice. Until both settings were read, [rules] is empty: the retention job then deletes
 * nothing from the recorder tables, because a default can be shorter than the user's choice. The
 * next daily run reads the settings again.
 */
@Singleton
class KeepHistoryChoice @Inject constructor() {

    @Volatile
    var rawDays: Int = KeepHistoryPrefs.DEFAULT_RAW_DAYS
        private set

    @Volatile
    var rollupDays: Int = KeepHistoryPrefs.DEFAULT_ROLLUP_DAYS
        private set

    @Volatile
    private var rawRead: Boolean = false

    @Volatile
    private var rollupRead: Boolean = false

    /** True after both saved settings were read at least once. */
    val loaded: Boolean
        get() = rawRead && rollupRead

    /** Reads the two settings once. */
    suspend fun load(preferences: PreferenceStore) {
        rawDays = KeepHistoryPrefs.rawDays(preferences.get(KeepHistoryPrefs.RAW_DAYS).first())
        rawRead = true
        rollupDays = KeepHistoryPrefs.rollupDays(preferences.get(KeepHistoryPrefs.ROLLUP_DAYS).first())
        rollupRead = true
    }

    /**
     * Reads the settings once when they were not read yet, waiting at most [timeoutMs]. It never
     * waits on the main thread ([onMainThread]); there, and when the read fails or is slow, the
     * settings stay unread and [rules] stays empty for this run.
     */
    fun ensureLoaded(preferences: PreferenceStore, onMainThread: () -> Boolean, timeoutMs: Long = LOAD_TIMEOUT_MS) {
        if (loaded || onMainThread()) return
        try {
            runBlocking(Dispatchers.IO) { withTimeoutOrNull(timeoutMs) { load(preferences) } }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            // The defaults stay for this run; the next run tries again.
        }
    }

    /** Follows the two settings until the calling coroutine is cancelled. */
    suspend fun follow(preferences: PreferenceStore) {
        if (!loaded) {
            try {
                load(preferences)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                // The collectors below try again.
            }
        }
        coroutineScope {
            launch {
                preferences.get(KeepHistoryPrefs.RAW_DAYS).collect {
                    rawDays = KeepHistoryPrefs.rawDays(it)
                    rawRead = true
                }
            }
            launch {
                preferences.get(KeepHistoryPrefs.ROLLUP_DAYS).collect {
                    rollupDays = KeepHistoryPrefs.rollupDays(it)
                    rollupRead = true
                }
            }
        }
    }

    /**
     * The store retention rules of the recorder tables for the current choices, or no rule while
     * the saved settings were not read ([loaded] is false). No rule means no deletion and no size
     * cap for the recorder tables in that run.
     */
    fun rules(): Set<RetentionRule> =
        if (loaded) RecorderRetentionRules.toStore(RecorderRetention.rules(rawDays, rollupDays)) else emptySet()

    private companion object {
        const val LOAD_TIMEOUT_MS = 2_000L
    }
}

/** Maps the recorder retention rules to store retention rules. */
internal object RecorderRetentionRules {

    /**
     * One store rule for each recorder rule, with the same table, time column, window, pin rule
     * and size cap. A rule that the store refuses (for example a name that is not a plain
     * identifier) is left out, so one bad rule never stops the retention job.
     */
    fun toStore(rules: List<RecorderRetentionRule>): Set<RetentionRule> = rules.mapNotNullTo(LinkedHashSet()) { rule ->
        try {
            RetentionRule(
                table = rule.table,
                timeColumn = rule.timeColumn,
                window = rule.window,
                pinAware = rule.pinAware,
                capBytes = rule.capBytes,
            )
        } catch (_: IllegalArgumentException) {
            null
        }
    }
}
