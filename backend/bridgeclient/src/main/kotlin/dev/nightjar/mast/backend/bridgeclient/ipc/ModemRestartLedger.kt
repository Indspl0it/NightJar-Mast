package dev.nightjar.mast.backend.bridgeclient.ipc

import nightjar.contract.v1.ModemCrash
import nightjar.contract.v1.ModemRestartEntry
import nightjar.contract.v1.ModemRestartRecord
import nightjar.contract.v1.NormalizedEvent
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.StandardCopyOption

/**
 * What the app has handled of the persistent modem restart record of the bridge.
 *
 * @property generation Generation of the bridge record. 0 means "no record seen" (restarts that
 *   an older bridge reported without a number).
 * @property count Restarts of that generation that the app has handled. Unsigned.
 * @property total Restarts that the app handled in all generations. It never falls. The cell bar
 *   check reads it, so a restart of the modem makes it rise exactly once.
 */
data class ModemRestartMark(val generation: Long, val count: Long, val total: Long)

/** Keeps the [ModemRestartMark] across app processes. */
interface ModemRestartMarkStore {
    /** The stored mark, or null when none is stored or the stored text is not valid. */
    fun load(): ModemRestartMark?

    /** Stores the mark. Returns false when the write failed. The old value then stays. */
    fun save(mark: ModemRestartMark): Boolean

    companion object {
        /** Stores nothing. */
        val NONE: ModemRestartMarkStore = object : ModemRestartMarkStore {
            override fun load(): ModemRestartMark? = null

            override fun save(mark: ModemRestartMark): Boolean = true
        }
    }
}

/**
 * Keeps the mark in one small text file. A write goes to a temporary file first and then replaces
 * the old file by a rename, so a reader (also after the app process died in the middle of a
 * write) sees the old mark or the new one. It writes only at a modem restart, so no fast path is
 * needed.
 */
class FileModemRestartMarkStore(private val file: File) : ModemRestartMarkStore {

    override fun load(): ModemRestartMark? = try {
        if (!file.isFile || file.length() > MAX_FILE_BYTES) {
            null
        } else {
            parse(file.readText(Charsets.US_ASCII))
        }
    } catch (_: IOException) {
        null
    } catch (_: SecurityException) {
        null
    }

    override fun save(mark: ModemRestartMark): Boolean = try {
        val temp = File(file.parentFile, file.name + TEMP_SUFFIX)
        temp.writeText("${mark.generation} ${mark.count} ${mark.total}\n", Charsets.US_ASCII)
        try {
            Files.move(
                temp.toPath(),
                file.toPath(),
                StandardCopyOption.ATOMIC_MOVE,
                StandardCopyOption.REPLACE_EXISTING,
            )
            true
        } catch (error: IOException) {
            temp.delete()
            throw error
        }
    } catch (_: IOException) {
        false
    } catch (_: SecurityException) {
        false
    }

    private fun parse(text: String): ModemRestartMark? {
        val parts = text.trim().split(' ')
        if (parts.size != 3) return null
        val generation = parts[0].toLongOrNull() ?: return null
        val count = parts[1].toLongOrNull() ?: return null
        val total = parts[2].toLongOrNull()?.takeIf { it >= 0L } ?: return null
        return ModemRestartMark(generation, count, total)
    }

    private companion object {
        const val MAX_FILE_BYTES = 128L
        const val TEMP_SUFFIX = ".tmp"
    }
}

/** One restart that the app did not see live, with the record count right after it. */
data class MissedRestart(
    val entry: ModemRestartEntry,
    val generation: Long,
    val countAfter: Long,
    /**
     * Restarts of the same catch-up that have no entry (the record keeps the newest 8). Set on the
     * newest restart only, 0 on the others. Capped at [Int.MAX_VALUE].
     */
    val unseenBefore: Int = 0,
)

/**
 * Tells a modem restart that the app saw from one that it missed, and counts each restart once.
 *
 * Three paths bring a restart:
 * - a live or replayed `ModemCrash` event carries the generation and count of the bridge record
 *   ([process]);
 * - the record in `HelloAck` holds the restarts that the app did not see, for example when the
 *   bridge restarted with a new event ring or the app lost its resume point ([catchUp]);
 * - an older bridge sends no number ([process] counts such an event as one restart).
 *
 * The count inside one generation never falls, so a number that the ledger already holds is a
 * restart that it handled. A new generation (the bridge record was new or damaged) starts at 0.
 * After [catchUp] made events for restarts, [process] drops the real events of those restarts if
 * they come from the new ring, so a restart reaches the bus once.
 *
 * The first record that this ledger sees is a baseline: restarts before it are history, not
 * missed restarts. Thread safe.
 *
 * @param store Keeps the mark across app processes.
 */
class ModemRestartLedger(private val store: ModemRestartMarkStore = ModemRestartMarkStore.NONE) {

    private val lock = Any()
    private var loaded = false
    private var mark: ModemRestartMark? = null

    // The restarts that [catchUp] made events for, of one generation. Memory only: the replay
    // that these ranges filter comes right after the catch-up, in the same session.
    private var madeGeneration = 0L
    private var madeFrom = 0L
    private var madeTo = 0L

    /** Writes that failed. The count in memory stays right. */
    @Volatile
    var saveFailures: Long = 0L
        private set

    /** Restarts handled so far, across generations. It never falls. */
    fun total(): Long = synchronized(lock) {
        load()
        mark?.total ?: 0L
    }

    /**
     * Takes the number of the record that one `ModemCrash` event carries, and returns false when
     * the event is a duplicate of a restart that [catchUp] made an event for. The caller then
     * does not hand the event on.
     */
    fun process(event: NormalizedEvent): Boolean {
        val crash = event.modem_crash ?: return true
        val restart = ModemRestarts.isRestart(crash)
        synchronized(lock) {
            load()
            if (crash.restart_generation == 0L) {
                // An older bridge: the event has no number, so it counts as one restart.
                if (restart) addToTotal(1L)
                return true
            }
            if (isMadeUp(crash, restart)) return false
            noteStamp(crash.restart_generation, crash.restart_count, restart)
            return true
        }
    }

    /**
     * Keeps [record] as the baseline when the ledger holds no mark yet. Restarts before the
     * baseline are history. It changes nothing when a mark exists: the events of the stream
     * move it.
     */
    fun baseline(record: ModemRestartRecord) {
        synchronized(lock) {
            load()
            if (mark == null && record.generation != 0L) {
                save(ModemRestartMark(record.generation, record.count, 0L))
            }
        }
    }

    /**
     * Compares the record of `HelloAck` with what the app handled. Returns the restarts that the
     * app did not see, oldest first, and moves the mark to the record. Older restarts than the
     * record keeps entries for are counted in [total] but have no entry.
     */
    fun catchUp(record: ModemRestartRecord): List<MissedRestart> {
        synchronized(lock) {
            return catchUpLocked(record)
        }
    }

    private fun catchUpLocked(record: ModemRestartRecord): List<MissedRestart> {
        load()
        if (record.generation == 0L) return emptyList()
        val held = mark
        if (held == null) {
            // The first record: a baseline. Restarts before it are history.
            save(ModemRestartMark(record.generation, record.count, 0L))
            return emptyList()
        }
        val fresh = when {
            held.generation != record.generation -> record.count
            java.lang.Long.compareUnsigned(record.count, held.count) > 0 -> record.count - held.count
            else -> {
                // The count did not rise (or fell): nothing is new. Follow the record.
                if (record.count != held.count) save(held.copy(count = record.count))
                return emptyList()
            }
        }
        save(ModemRestartMark(record.generation, record.count, saturatingAdd(held.total, fresh)))
        val take = if (java.lang.Long.compareUnsigned(fresh, record.recent.size.toLong()) < 0) {
            fresh.toInt()
        } else {
            record.recent.size
        }
        val entries = record.recent.takeLast(take)
        if (entries.isNotEmpty()) {
            madeGeneration = record.generation
            madeTo = record.count
            madeFrom = record.count - (entries.size - 1)
        }
        // Unsigned: fresh is at least the number of entries.
        val unseen = fresh - entries.size
        val unseenCapped = if (java.lang.Long.compareUnsigned(unseen, Int.MAX_VALUE.toLong()) > 0) Int.MAX_VALUE else unseen.toInt()
        return entries.mapIndexed { index, entry ->
            MissedRestart(
                entry = entry,
                generation = record.generation,
                countAfter = record.count - (entries.size - 1 - index),
                unseenBefore = if (index == entries.size - 1) unseenCapped else 0,
            )
        }
    }

    private fun isMadeUp(crash: ModemCrash, restart: Boolean): Boolean {
        if (madeGeneration == 0L || crash.restart_generation != madeGeneration) return false
        // A restart event carries the number of the restart. A crash event carries the number
        // before the restart that follows it.
        val number = if (restart) crash.restart_count else crash.restart_count + 1
        val kind = restart || crash.to_state == ModemCrash.ModemState.MODEM_STATE_CRASHED
        return kind &&
            java.lang.Long.compareUnsigned(number, madeFrom) >= 0 &&
            java.lang.Long.compareUnsigned(number, madeTo) <= 0
    }

    private fun noteStamp(generation: Long, count: Long, restart: Boolean) {
        val held = mark
        when {
            held == null -> save(ModemRestartMark(generation, count, if (restart) 1L else 0L))
            held.generation != generation ->
                save(ModemRestartMark(generation, count, saturatingAdd(held.total, count)))
            java.lang.Long.compareUnsigned(count, held.count) > 0 ->
                save(ModemRestartMark(generation, count, saturatingAdd(held.total, count - held.count)))
        }
    }

    /** Counts restarts that carry no number, and keeps the generation and count of the mark. */
    private fun addToTotal(fresh: Long) {
        val held = mark
        save(ModemRestartMark(held?.generation ?: 0L, held?.count ?: 0L, saturatingAdd(held?.total ?: 0L, fresh)))
    }

    private fun save(next: ModemRestartMark) {
        mark = next
        if (!store.save(next)) saveFailures++
    }

    private fun load() {
        if (loaded) return
        loaded = true
        mark = store.load()
    }

    private fun saturatingAdd(a: Long, b: Long): Long {
        val sum = a + b
        // Both are not negative in practice. A wrap would show as a negative sum.
        return if (sum < 0L || b < 0L) Long.MAX_VALUE else sum
    }
}

/** The restart rule that the bridge and the reconcile trigger use. */
object ModemRestarts {
    /** True for a change to running from a state that is not running. */
    fun isRestart(crash: ModemCrash): Boolean =
        crash.to_state == ModemCrash.ModemState.MODEM_STATE_RUNNING &&
            crash.from_state != ModemCrash.ModemState.MODEM_STATE_RUNNING
}
