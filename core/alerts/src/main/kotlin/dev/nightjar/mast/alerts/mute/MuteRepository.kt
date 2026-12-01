package dev.nightjar.mast.alerts.mute

import dev.nightjar.mast.alerts.decide.Mute
import dev.nightjar.mast.alerts.decide.MuteSet
import dev.nightjar.mast.dal.api.plugin.SimSlot
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.util.concurrent.atomic.AtomicBoolean

/**
 * The mutes in force now.
 *
 * @property known False until the mute rows were read once. While false, [mutes] is empty, so no
 *   alert is muted: an unknown mute state never hides an alert.
 * @property mutes The mutes that the user did not remove, oldest first. A mute can have ended or
 *   not have started: no timer drops it. Ask [activeAt] or [isMuted] with the time of the decision.
 * @property readFailed True when the latest read of the rows failed. [mutes] then holds the last
 *   rows read, and their end times still apply.
 * @property skippedRows Rows that were not valid (blank signal, negative start, end before start)
 *   or past the row limit. They mute nothing.
 */
data class ActiveMutes(
    val known: Boolean,
    val mutes: List<MuteRecord>,
    val readFailed: Boolean = false,
    val skippedRows: Int = 0,
) {
    /** The mutes in the form that the alert decider uses. */
    val muteSet: MuteSet = if (mutes.isEmpty()) {
        MuteSet.NONE
    } else {
        MuteSet(mutes.map { Mute(it.signalId, it.sim, it.mutedMs, it.untilMs) })
    }

    /** The mutes in force at [nowMs]. A mute that ended before [nowMs] is not in the list. */
    fun activeAt(nowMs: Long): List<MuteRecord> = mutes.filter { it.activeAt(nowMs) }

    /** True when a mute in force at [nowMs] covers [signalId] for [sim] (null = all SIM slots). */
    fun isMuted(signalId: String, sim: SimSlot?, nowMs: Long): Boolean =
        mutes.any { it.activeAt(nowMs) && it.signalId == signalId && (it.sim == null || it.sim == sim) }

    companion object {
        /** The state before the first read. */
        val UNKNOWN: ActiveMutes = ActiveMutes(known = false, mutes = emptyList())
    }
}

/** The result of [MuteRepository.mute]. */
sealed interface MuteResult {
    /** The mute row was added. */
    data class Muted(val id: Long, val untilMs: Long?) : MuteResult

    /** An active mute already covers this signal and SIM for at least as long. Nothing was added. */
    data class AlreadyMuted(val id: Long, val untilMs: Long?) : MuteResult

    /** The signal ID is not valid. */
    data object InvalidSignal : MuteResult

    /** The wall clock is before the Unix epoch, so no start time can be stored. */
    data object ClockNotValid : MuteResult

    /**
     * The row could not be written.
     *
     * @property errorType The simple class name of the error, never its message.
     */
    data class Failed(val errorType: String) : MuteResult
}

/** The result of [MuteRepository.unmute]. */
enum class UnmuteResult {
    /** The unmute time is set. */
    UNMUTED,

    /** The mute was removed before. Nothing changed. */
    ALREADY_UNMUTED,

    /** No mute has this ID. */
    NOT_FOUND,

    /** The wall clock is before the Unix epoch. Nothing changed. */
    CLOCK_NOT_VALID,

    /** The write failed. The mute stays in force. */
    FAILED,
}

/**
 * Adds and removes mutes, and publishes the mutes in force.
 *
 * Rules:
 * - A mute is a row in the mute log. Muting never deletes data and never stops detection: it only
 *   changes how the alert decider notifies. The incident still shows in Timeline, marked as muted.
 * - Unmuting sets the unmute time of the row. The row stays.
 * - A mute ends at its end time without a write and without a timer. [active] keeps the rows and
 *   each reader asks [ActiveMutes.activeAt] with the time of its own decision or list, so a change
 *   of the wall clock takes effect at once.
 * - Before the first read, and when no read ever worked, [active] is [ActiveMutes.UNKNOWN]: no
 *   alert is muted. A failed or ended read waits for an event: a mute or unmute write, or a call
 *   to [refresh]. There is no retry timer.
 * - Everything stays on the phone. Nothing here sends data anywhere.
 *
 * @param log The mute rows.
 * @param scope The scope that reads the rows.
 * @param wallClockMs The wall clock, in milliseconds since the Unix epoch.
 */
class MuteRepository(
    private val log: MuteLog,
    private val scope: CoroutineScope,
    private val wallClockMs: () -> Long,
) {
    private val started = AtomicBoolean(false)
    private val writeLock = Mutex()
    private val rows = MutableStateFlow<List<MuteRecord>?>(null)
    private val readFailed = MutableStateFlow(false)
    private val mutableActive = MutableStateFlow(ActiveMutes.UNKNOWN)

    /** Holds one wish to read the rows again. It ends the wait after a failed or ended read. */
    private val rereads = Channel<Unit>(Channel.CONFLATED)

    /** The mutes in force now. */
    val active: StateFlow<ActiveMutes> = mutableActive.asStateFlow()

    /**
     * Starts to read the rows. Returns false when it was already started.
     */
    fun start(): Boolean {
        if (!started.compareAndSet(false, true)) return false
        scope.launch { readRows() }
        return true
    }

    /**
     * Reads the rows again after a failed or ended read. Call it when the store can be read again,
     * for example after it opened. It does nothing while the read works.
     */
    fun refresh() {
        rereads.trySend(Unit)
    }

    /**
     * Mutes [signalId] for [sim] (null = all SIM slots) for [duration]. See [MuteResult] for the
     * outcomes. Never throws, except for cancellation.
     */
    suspend fun mute(signalId: String, sim: SimSlot?, duration: MuteDuration, source: MuteSource): MuteResult =
        insertMute(signalId, sim, source) { now -> duration.millis?.let { saturatingAdd(now, it) } }

    /**
     * Mutes [signalId] for [sim] (null = all SIM slots) until the wall-clock time [untilMs], or until
     * the user removes the mute when [untilMs] is null. An end that is not after the wall clock now
     * writes nothing and gives [MuteResult.Failed]. See [MuteResult] for the other outcomes. Never
     * throws, except for cancellation.
     */
    suspend fun muteUntil(signalId: String, sim: SimSlot?, untilMs: Long?, source: MuteSource): MuteResult =
        insertMute(signalId, sim, source) { untilMs }

    /** Adds one mute row. [untilOf] gives the end for the wall clock now, or null for no end. */
    private suspend fun insertMute(
        signalId: String,
        sim: SimSlot?,
        source: MuteSource,
        untilOf: (Long) -> Long?,
    ): MuteResult {
        if (!isValidSignalId(signalId)) return MuteResult.InvalidSignal
        return writeLock.withLock {
            val now = readClock() ?: return@withLock MuteResult.ClockNotValid
            val until = untilOf(now)
            if (until != null && until <= now) return@withLock MuteResult.Failed(END_NOT_AFTER_NOW)
            val covering = rows.value.orEmpty().firstOrNull { row ->
                row.activeAt(now) && row.signalId == signalId && row.sim == sim &&
                    (row.untilMs == null || (until != null && row.untilMs >= until))
            }
            if (covering != null) return@withLock MuteResult.AlreadyMuted(covering.id, covering.untilMs)
            val record = MuteRecord(
                signalId = signalId,
                sim = sim,
                mutedMs = now,
                untilMs = until,
                source = source,
            )
            try {
                MuteResult.Muted(log.insert(record), until)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                MuteResult.Failed(errorType(e))
            } finally {
                rereads.trySend(Unit)
            }
        }
    }

    /** Removes the mute [id]. See [UnmuteResult] for the outcomes. Never throws, except for cancellation. */
    suspend fun unmute(id: Long): UnmuteResult = writeLock.withLock {
        if (id <= 0L) return@withLock UnmuteResult.NOT_FOUND
        val known = rows.value?.firstOrNull { it.id == id }
        if (known?.unmutedMs != null) return@withLock UnmuteResult.ALREADY_UNMUTED
        val now = readClock() ?: return@withLock UnmuteResult.CLOCK_NOT_VALID
        try {
            if (log.unmute(id, now)) UnmuteResult.UNMUTED else UnmuteResult.NOT_FOUND
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            UnmuteResult.FAILED
        } finally {
            rereads.trySend(Unit)
        }
    }

    private suspend fun readRows() {
        while (scope.isActive) {
            try {
                log.observeAll().collect { list ->
                    readFailed.value = false
                    rows.value = list
                    publish(list)
                }
                // The flow ended. Keep the last rows and read again at the next event.
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                readFailed.value = true
                publish(rows.value)
            }
            rereads.receive()
        }
    }

    /** Publishes the mutes that the user did not remove, with the check of the clock. */
    private fun publish(list: List<MuteRecord>?) {
        if (list == null) {
            mutableActive.value = ActiveMutes.UNKNOWN.copy(readFailed = readFailed.value)
            return
        }
        if (readClock() == null) {
            // A clock before the epoch cannot order the mutes. Mute nothing until it is valid.
            mutableActive.value = ActiveMutes(known = false, mutes = emptyList(), readFailed = readFailed.value)
            return
        }
        val limited = if (list.size > MAX_ROWS) list.subList(0, MAX_ROWS) else list
        var skipped = list.size - limited.size
        val active = ArrayList<MuteRecord>()
        for (row in limited) {
            if (!isValidRow(row)) {
                skipped++
                continue
            }
            if (row.unmutedMs == null) active += row
        }
        active.sortBy { it.mutedMs }
        mutableActive.value = ActiveMutes(
            known = true,
            mutes = active,
            readFailed = readFailed.value,
            skippedRows = skipped,
        )
    }

    private fun readClock(): Long? {
        val now = try {
            wallClockMs()
        } catch (e: Exception) {
            return null
        }
        return now.takeIf { it >= 0L }
    }

    companion object {
        /** The most rows read, newest first. Older rows past the limit mute nothing. */
        const val MAX_ROWS: Int = 10_000

        /** The longest signal ID. */
        const val MAX_SIGNAL_ID_LENGTH: Int = 64

        /** The [MuteResult.Failed] error type of a mute whose end is not after the wall clock now. */
        const val END_NOT_AFTER_NOW: String = "EndNotAfterNow"

        /** True when [id] is 1 to [MAX_SIGNAL_ID_LENGTH] characters from a-z, 0-9, '_', '.', ':' and '-'. */
        fun isValidSignalId(id: String): Boolean =
            id.length in 1..MAX_SIGNAL_ID_LENGTH &&
                id.all { it in 'a'..'z' || it in '0'..'9' || it == '_' || it == '.' || it == ':' || it == '-' }

        internal fun isValidRow(row: MuteRecord): Boolean =
            row.signalId.isNotBlank() && row.mutedMs >= 0L && (row.untilMs == null || row.untilMs >= row.mutedMs)

        private fun saturatingAdd(a: Long, b: Long): Long = if (Long.MAX_VALUE - a < b) Long.MAX_VALUE else a + b

        private fun errorType(e: Exception): String = e::class.java.simpleName.ifEmpty { "unknown" }
    }
}
