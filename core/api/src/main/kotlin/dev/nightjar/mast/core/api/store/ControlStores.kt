package dev.nightjar.mast.core.api.store

import dev.nightjar.mast.core.api.model.entity.BackupManifest
import dev.nightjar.mast.core.api.model.entity.DownloadLogEntry
import dev.nightjar.mast.core.api.model.entity.JournalRecord
import dev.nightjar.mast.core.api.model.entity.TowerRecord
import dev.nightjar.mast.core.api.model.entity.TwoGPresenceRecord
import dev.nightjar.mast.core.api.model.entity.WifiFamiliarRecord
import dev.nightjar.mast.core.api.model.policy.DesiredStateEntry
import dev.nightjar.mast.core.api.model.policy.JournalState
import dev.nightjar.mast.core.api.model.policy.PolicyState
import dev.nightjar.mast.dal.api.plugin.SimSlot
import dev.nightjar.mast.dal.api.plugin.TxnId
import kotlinx.coroutines.flow.Flow
import nightjar.contract.v1.NetType

/**
 * The enforcement journal.
 *
 * Durability: [begin] returns only after the record is persisted. The journal entry exists before
 * any change, so a crash at any later point leaves a record that the restore can use. Every
 * [transition] is persisted before it returns too.
 *
 * Allowed state changes: BEGUN to COMMITTED, ABORTED or FAILED; COMMITTED or FAILED to REVERTED (a
 * failed change can leave a written value that a revert puts back). Every other
 * change is refused.
 *
 * @since apiLevel 1
 */
public interface JournalStore {
    /**
     * Persists [record] before any change. The record state must be [JournalState.BEGUN] and its
     * transaction ID must be new. Returns false and stores nothing otherwise.
     */
    public suspend fun begin(record: JournalRecord): Boolean

    /**
     * Moves the transaction [txn] to [state] at [atMs]. [readback] is the value read back after a
     * commit or a revert. [abortReason] says why a transaction was aborted or failed. Returns false
     * and changes nothing when the transaction is unknown or the change is not allowed.
     */
    public suspend fun transition(
        txn: TxnId,
        state: JournalState,
        atMs: Long,
        readback: String? = null,
        abortReason: String? = null,
    ): Boolean

    /** The record of [txn], or null when it is unknown. */
    public suspend fun get(txn: TxnId): JournalRecord?

    /**
     * The transactions that are not resolved: still BEGUN after a crash, or COMMITTED, risky and
     * not confirmed while their watchdog time runs. Oldest first. The startup check reads them.
     */
    public suspend fun unresolved(): List<JournalRecord>

    /** The records newest first, at most [limit], before the transaction [before] when it is not null. */
    public suspend fun newestFirst(limit: Int, before: TxnId? = null): List<JournalRecord>

    /** The records newest first. It emits the current list and then every change. */
    public fun observe(limit: Int): Flow<List<JournalRecord>>
}

/**
 * The store of partition backups.
 *
 * Ordering: lists are newest first.
 *
 * @since apiLevel 1
 */
public interface BackupManifestStore {
    /** Adds [manifest] and returns its ID. */
    public suspend fun add(manifest: BackupManifest): Long

    /** All backups, newest first. */
    public suspend fun list(): List<BackupManifest>

    /** The newest backup of [partition], or null when there is none. */
    public suspend fun latest(partition: String): BackupManifest?

    /** Records that the backup [id] was verified at [atMs]. Does nothing when it does not exist. */
    public suspend fun markVerified(id: Long, atMs: Long)

    /** Records that the backup [id] was exported at [atMs]. Does nothing when it does not exist. */
    public suspend fun markExported(id: Long, atMs: Long)
}

/**
 * The request log of the downloader.
 *
 * Ordering: lists are newest first.
 *
 * Retention: [purgeBefore] removes old entries. The retention time is a setting of the store owner.
 *
 * @since apiLevel 1
 */
public interface DownloadLogStore {
    /** Appends [entry] and returns its ID. */
    public suspend fun append(entry: DownloadLogEntry): Long

    /** The newest entries, at most [limit]. It emits the current list and then every change. */
    public fun observe(limit: Int): Flow<List<DownloadLogEntry>>

    /** Removes the entries older than [cutoffMs]. Returns the number removed. */
    public suspend fun purgeBefore(cutoffMs: Long): Int
}

/**
 * The store of the policy state and the desired values.
 *
 * Durability: a change survives a process restart after the call returns, so the protection level
 * and an active lockdown come back after a restart.
 *
 * @since apiLevel 1
 */
public interface PolicyStateStore {
    /** The policy state of [sim], or null when none is stored. */
    public suspend fun get(sim: SimSlot): PolicyState?

    /** Inserts or replaces the policy state of its SIM. */
    public suspend fun put(state: PolicyState)

    /** The policy state of every SIM. It emits the current list and then every change. */
    public fun observe(): Flow<List<PolicyState>>

    /** The stored desired values. */
    public suspend fun desired(): List<DesiredStateEntry>

    /** Replaces all desired values with [entries] in one transaction. */
    public suspend fun replaceDesired(entries: List<DesiredStateEntry>)
}

/**
 * The store of known towers: the downloaded bulk region data and the towers that the phone saw.
 *
 * @since apiLevel 1
 */
public interface TowerStore {
    /** The tower with this identity, or null. */
    public suspend fun get(radio: NetType, mcc: Int, mnc: Int, area: Long, cid: Long): TowerRecord?

    /** The towers with a location in [box], at most [limit]. */
    public suspend fun queryBox(box: GeoBox, limit: Int): List<TowerRecord>

    /** Inserts or replaces [records] in one transaction, for example after a region download. */
    public suspend fun upsertAll(records: List<TowerRecord>)

    /** The number of stored towers. */
    public suspend fun count(): Long

    /**
     * The position of the tower from downloaded cell data (not from the fixes of this phone), or null
     * when the phone has no such row. The row of the own history never answers here: its position is
     * where the phone was, not where the tower stands.
     */
    public suspend fun databasePosition(radio: NetType, mcc: Int, mnc: Int, area: Long, cid: Long): TowerRecord? = null

    /**
     * The records of [keys] in one call, for a list. A tower with no record is not in the map. The
     * default calls [get] for each key. A database answers with a few grouped queries.
     */
    public suspend fun getAll(keys: Collection<TowerKey>): Map<TowerKey, TowerRecord> {
        val out = LinkedHashMap<TowerKey, TowerRecord>()
        for (key in keys) get(key.radio, key.mcc, key.mnc, key.area, key.cid)?.let { out[key] = it }
        return out
    }

    /**
     * The downloaded-data positions of [keys] in one call (see [databasePosition]). A tower with no
     * such row is not in the map. The default calls [databasePosition] for each key.
     */
    public suspend fun databasePositions(keys: Collection<TowerKey>): Map<TowerKey, TowerRecord> {
        val out = LinkedHashMap<TowerKey, TowerRecord>()
        for (key in keys) databasePosition(key.radio, key.mcc, key.mnc, key.area, key.cid)?.let { out[key] = it }
        return out
    }
}

/**
 * The identity of one tower in the tower store.
 *
 * @since apiLevel 1
 */
public data class TowerKey(
    public val radio: NetType,
    public val mcc: Int,
    public val mnc: Int,
    public val area: Long,
    public val cid: Long,
)

/**
 * The store of 2G presence: on which days the phone used 2G cells of a network at a place. A place
 * where 2G is normal does not raise a forced 2G alarm.
 *
 * @since apiLevel 1
 */
public interface TwoGPresenceStore {
    /** The record of [plmn] at [placeKey], or null. */
    public suspend fun get(plmn: String, placeKey: String): TwoGPresenceRecord?

    /** The records of every network at [placeKey]. */
    public suspend fun forPlace(placeKey: String): List<TwoGPresenceRecord>

    /**
     * Records that the phone used 2G cells of [plmn] at [placeKey] on [day] (days since the epoch).
     * A day counts once, also when it is recorded many times. [sibGeranSeen] true is kept once set.
     * Returns the updated record.
     */
    public suspend fun markDay(plmn: String, placeKey: String, day: Long, sibGeranSeen: Boolean): TwoGPresenceRecord

    /** Records the time of an incident at [placeKey] on [plmn]. Does nothing when no record exists. */
    public suspend fun markIncident(plmn: String, placeKey: String, atMs: Long)
}

/**
 * The store of familiar Wi-Fi networks. It holds only keyed hashes, never a BSSID or SSID.
 *
 * @since apiLevel 1
 */
public interface WifiFamiliarStore {
    /** The record of the access point [bssidHash], or null. */
    public suspend fun get(bssidHash: String): WifiFamiliarRecord?

    /**
     * Records that the phone used the access point [bssidHash] of network [ssidHash] on [day] (days
     * since the epoch). A day counts once. Returns the updated record.
     */
    public suspend fun markDay(bssidHash: String, ssidHash: String, day: Long): WifiFamiliarRecord

    /** Removes the records whose last day is before [day]. Returns the number removed. */
    public suspend fun purgeUnseenSince(day: Long): Int
}
