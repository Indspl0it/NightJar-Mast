package dev.nightjar.mast.policy.reconcile.diff

import dev.nightjar.mast.core.api.security.NjLog
import dev.nightjar.mast.dal.api.plugin.SimSlot
import dev.nightjar.mast.dal.api.plugin.TxnId
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.StandardCopyOption

/** One feature of one SIM that drifts. */
data class DriftKey(val featureId: String, val sim: SimSlot)

/**
 * The drift history of one feature of one SIM, as it is stored.
 *
 * @property times when each drift episode was found, wall-clock milliseconds, oldest first.
 * @property lastTxn the transaction whose value drifted last time. A drift of the same transaction
 *   is the same episode and counts once.
 * @property heldSinceMs when the hold started, or null when the feature is not held.
 * @property reason why the feature is held, or null: [DriftLedger.REASON_PHONE_RESETS] for a
 *   feature that the phone keeps resetting.
 */
@Serializable
data class DriftEntry(
    @SerialName("feature") val featureId: String,
    @SerialName("sim") val sim: Int,
    @SerialName("times") val times: List<Long> = emptyList(),
    @SerialName("last_txn") val lastTxn: Long? = null,
    @SerialName("held_since_ms") val heldSinceMs: Long? = null,
    @SerialName("reason") val reason: String? = null,
)

/** All drift histories, as they are stored. */
@Serializable
data class DriftSnapshot(@SerialName("entries") val entries: List<DriftEntry> = emptyList())

/** Keeps the drift histories across restarts. */
interface DriftStateStore {
    /** The stored histories, or null when none are stored or the data cannot be read. */
    suspend fun load(): DriftSnapshot?

    /**
     * Replaces the stored histories.
     *
     * @throws IOException when they cannot be stored.
     */
    suspend fun save(snapshot: DriftSnapshot)
}

/** The result of one drift for the ledger. */
data class DriftCount(val recurrences: Int, val held: Boolean, val newlyHeld: Boolean)

/**
 * Counts drift episodes per feature and SIM, and keeps the holds. The reconciler puts a value back
 * that the phone or an OEM service changed. When the phone resets the same feature a second time
 * in a row ([MAX_RESETS] episodes, counted with no timer), the ledger holds the feature: NightJar
 * stops putting it back and reports that the phone keeps changing it back. The user's own change,
 * or Resume on the shield sheet, ends the hold and the count. A held feature is not applied again
 * until then.
 *
 * It is safe to call from several coroutines.
 */
class DriftLedger(private val store: DriftStateStore) {
    private val mutex = Mutex()
    private var entries: LinkedHashMap<DriftKey, DriftEntry>? = null
    private val heldFlow = MutableStateFlow<Set<DriftKey>>(emptySet())

    /** The held features. It is empty until the first call loads the ledger. */
    val holds: StateFlow<Set<DriftKey>> = heldFlow.asStateFlow()

    /** Loads the stored histories. Later calls load on first use too. */
    suspend fun load() {
        mutex.withLock { loaded() }
    }

    /** True when [featureId] of [sim] is held. */
    suspend fun isHeld(featureId: String, sim: SimSlot): Boolean = mutex.withLock {
        loaded()[DriftKey(featureId, sim)]?.heldSinceMs != null
    }

    /**
     * The held features of [sim] with the reason [HOLD_REASON], in the form of the holds of the
     * policy merge.
     */
    fun safetyHolds(sim: SimSlot): Map<String, String> =
        heldFlow.value.filter { it.sim == sim }.associate { it.featureId to HOLD_REASON }

    /**
     * Records a drift of the value that transaction [txn] left, found at [nowMs]. A second drift of
     * the same transaction is the same episode: it is not counted again. The [MAX_RESETS]th episode
     * of a feature, with no change of the user between, holds the feature with the reason
     * [REASON_PHONE_RESETS] ([DriftCount.newlyHeld] is then true). Episodes are counted, not timed:
     * the time of an episode is only stored for the screen.
     */
    suspend fun recordDrift(
        featureId: String,
        sim: SimSlot,
        txn: TxnId,
        nowMs: Long,
    ): DriftCount = mutex.withLock {
        val map = loaded()
        val key = DriftKey(featureId, sim)
        val before = map[key] ?: DriftEntry(featureId, sim.index)
        if (before.lastTxn == txn.value) {
            return@withLock DriftCount(before.times.size, before.heldSinceMs != null, newlyHeld = false)
        }
        val times = (before.times + nowMs).takeLast(MAX_TIMES)
        val alreadyHeld = before.heldSinceMs != null
        val fight = !alreadyHeld && times.size >= MAX_RESETS
        val after = if (fight) {
            before.copy(times = times, lastTxn = txn.value, heldSinceMs = nowMs, reason = REASON_PHONE_RESETS)
        } else {
            before.copy(times = times, lastTxn = txn.value)
        }
        map.remove(key)
        map[key] = after
        trim(map)
        persist(map)
        DriftCount(times.size, alreadyHeld || fight, newlyHeld = fight)
    }

    /**
     * Holds [featureId] of [sim] at [nowMs] without a drift. Returns false when the feature was
     * already held. [reason] tells the screen why, or is null.
     */
    suspend fun hold(featureId: String, sim: SimSlot, nowMs: Long, reason: String? = null): Boolean = mutex.withLock {
        val map = loaded()
        val key = DriftKey(featureId, sim)
        val before = map[key] ?: DriftEntry(featureId, sim.index)
        if (before.heldSinceMs != null) return@withLock false
        map.remove(key)
        map[key] = before.copy(heldSinceMs = nowMs, reason = reason)
        trim(map)
        persist(map)
        true
    }

    /**
     * Ends the drift hold of [featureId] of [sim] and forgets its history. Returns false when it was
     * not held.
     */
    suspend fun release(featureId: String, sim: SimSlot): Boolean = mutex.withLock {
        val map = loaded()
        val key = DriftKey(featureId, sim)
        val held = map[key]?.heldSinceMs != null
        map.remove(key)
        persist(map)
        held
    }

    private suspend fun loaded(): LinkedHashMap<DriftKey, DriftEntry> {
        entries?.let { return it }
        val snapshot = try {
            store.load()
        } catch (e: IOException) {
            NjLog.w(TAG, "The drift history cannot be read.", e)
            null
        }
        val map = LinkedHashMap<DriftKey, DriftEntry>()
        for (entry in snapshot?.entries.orEmpty()) {
            if (entry.featureId.isBlank() || entry.sim < SimSlot.DEVICE.index) continue
            // The "service lost" hold is gone. A stored hold with that reason is dropped. A hold with
            // another reason stays until the user changes the feature.
            val kept = if (entry.reason == REMOVED_SIGNAL_LOSS_REASON) {
                entry.copy(heldSinceMs = null, reason = null)
            } else {
                entry
            }
            // An entry with no drift time and no hold carries nothing to count.
            if (kept.times.isEmpty() && kept.heldSinceMs == null) continue
            map[DriftKey(entry.featureId, SimSlot(entry.sim))] = kept.copy(times = kept.times.takeLast(MAX_TIMES))
        }
        trim(map)
        entries = map
        publish(map)
        return map
    }

    private suspend fun persist(map: LinkedHashMap<DriftKey, DriftEntry>) {
        publish(map)
        try {
            store.save(DriftSnapshot(map.values.toList()))
        } catch (e: IOException) {
            // The hold still applies in memory; it is stored again with the next change.
            NjLog.w(TAG, "The drift history cannot be stored.", e)
        }
    }

    private fun publish(map: Map<DriftKey, DriftEntry>) {
        heldFlow.value = map.filterValues { it.heldSinceMs != null }.keys.toSet()
    }

    /** Drops the oldest histories without a hold when there are too many. Holds are never dropped. */
    private fun trim(map: LinkedHashMap<DriftKey, DriftEntry>) {
        val iterator = map.entries.iterator()
        var over = map.size - MAX_ENTRIES
        while (over > 0 && iterator.hasNext()) {
            if (iterator.next().value.heldSinceMs == null) {
                iterator.remove()
                over--
            }
        }
    }

    companion object {
        /** The reason that a held feature has in the policy merge. */
        const val HOLD_REASON: String = "drift_hold"

        /** The number of resets in a row after which NightJar stops putting a value back. */
        const val MAX_RESETS: Int = 2

        /** The reason of a hold that the ledger set because the phone keeps resetting the value. */
        const val REASON_PHONE_RESETS: String = "phone_resets"

        /** The reason of the hold that the removed "service lost" rule wrote. It is dropped on load. */
        const val REMOVED_SIGNAL_LOSS_REASON: String = "signal_loss"

        private const val MAX_TIMES: Int = 16
        private const val MAX_ENTRIES: Int = 256
        private const val TAG: String = "DriftLedger"
    }
}

/**
 * The drift histories in a JSON file in the app's private files folder. A write goes to a temporary
 * file first and then replaces the file. A missing, too large or broken file reads as null.
 *
 * @param io the dispatcher for file access. The app injects its IO dispatcher.
 */
class FileDriftStateStore(private val file: File, private val io: CoroutineDispatcher) : DriftStateStore {
    override suspend fun load(): DriftSnapshot? = withContext(io) {
        try {
            when {
                !file.isFile -> null
                file.length() > MAX_FILE_BYTES -> {
                    NjLog.w(TAG, "The drift file is too large and is ignored.")
                    null
                }
                else -> JSON.decodeFromString(DriftSnapshot.serializer(), file.readText(Charsets.UTF_8))
            }
        } catch (e: IOException) {
            NjLog.w(TAG, "The drift file cannot be read.", e)
            null
        } catch (e: SerializationException) {
            NjLog.w(TAG, "The drift file is not valid and is ignored.", e)
            null
        } catch (e: IllegalArgumentException) {
            NjLog.w(TAG, "The drift file is not valid and is ignored.", e)
            null
        }
    }

    override suspend fun save(snapshot: DriftSnapshot) {
        withContext(io) {
            val folder = file.absoluteFile.parentFile ?: throw IOException("The drift file has no folder.")
            if (!folder.isDirectory && !folder.mkdirs()) throw IOException("The drift folder cannot be made.")
            val temp = File(folder, file.name + ".tmp")
            temp.writeText(JSON.encodeToString(DriftSnapshot.serializer(), snapshot), Charsets.UTF_8)
            // File.renameTo does not replace an existing file on every platform. Files.move does.
            try {
                Files.move(temp.toPath(), file.toPath(), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
            } catch (e: IOException) {
                temp.delete()
                throw IOException("The drift file cannot be replaced.", e)
            }
        }
    }

    companion object {
        /** The largest drift file that is read. */
        const val MAX_FILE_BYTES: Long = 128 * 1024

        private const val TAG: String = "FileDriftStateStore"
        private val JSON = Json { ignoreUnknownKeys = true }
    }
}
