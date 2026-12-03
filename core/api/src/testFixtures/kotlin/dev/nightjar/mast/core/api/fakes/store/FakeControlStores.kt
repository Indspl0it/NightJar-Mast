package dev.nightjar.mast.core.api.fakes.store

import dev.nightjar.mast.core.api.model.entity.BackupManifest
import dev.nightjar.mast.core.api.model.entity.DownloadLogEntry
import dev.nightjar.mast.core.api.model.entity.TowerRecord
import dev.nightjar.mast.core.api.model.entity.TwoGPresenceRecord
import dev.nightjar.mast.core.api.model.entity.WifiFamiliarRecord
import dev.nightjar.mast.core.api.model.policy.DesiredStateEntry
import dev.nightjar.mast.core.api.model.policy.PolicyState
import dev.nightjar.mast.core.api.store.BackupManifestStore
import dev.nightjar.mast.core.api.store.DownloadLogStore
import dev.nightjar.mast.core.api.store.GeoBox
import dev.nightjar.mast.core.api.store.PolicyStateStore
import dev.nightjar.mast.core.api.store.TowerKey
import dev.nightjar.mast.core.api.store.TowerStore
import dev.nightjar.mast.core.api.store.TwoGPresenceStore
import dev.nightjar.mast.core.api.store.WifiFamiliarStore
import dev.nightjar.mast.dal.api.plugin.SimSlot
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.map
import nightjar.contract.v1.NetType

/**
 * An in-memory [BackupManifestStore]. It is thread-safe.
 *
 * [add] always assigns a new ID (1, 2, ...) and ignores the ID of the given manifest. Lists are
 * newest first: by backup time, then by ID.
 */
public class FakeBackupManifestStore : BackupManifestStore {
    private val lock = Any()
    private val manifests = LinkedHashMap<Long, BackupManifest>()
    private var nextId = 1L

    override suspend fun add(manifest: BackupManifest): Long = synchronized(lock) {
        val id = nextId++
        manifests[id] = manifest.copy(id = id)
        id
    }

    override suspend fun list(): List<BackupManifest> = synchronized(lock) { manifests.values.sortedWith(NEWEST) }

    override suspend fun latest(partition: String): BackupManifest? =
        synchronized(lock) { manifests.values.filter { it.partition == partition }.sortedWith(NEWEST).firstOrNull() }

    override suspend fun markVerified(id: Long, atMs: Long) {
        synchronized(lock) { manifests[id]?.let { manifests[id] = it.copy(verifiedMs = atMs) } }
    }

    override suspend fun markExported(id: Long, atMs: Long) {
        synchronized(lock) { manifests[id]?.let { manifests[id] = it.copy(exportedMs = atMs) } }
    }

    private companion object {
        val NEWEST: Comparator<BackupManifest> = compareByDescending<BackupManifest> { it.tsMs }.thenByDescending { it.id }
    }
}

/**
 * An in-memory [DownloadLogStore]. It is thread-safe.
 *
 * [append] assigns a new ID (1, 2, ...). [observe] lists newest first: by time, then by ID. It
 * emits the current list at once and then after each change.
 */
public class FakeDownloadLogStore : DownloadLogStore {
    private val lock = Any()
    private val entries = ArrayList<DownloadLogEntry>()
    private var nextId = 1L
    private val flow = MutableStateFlow<List<DownloadLogEntry>>(emptyList())

    /** Every entry, newest first, without a store call. */
    public val all: List<DownloadLogEntry>
        get() = flow.value

    override suspend fun append(entry: DownloadLogEntry): Long = synchronized(lock) {
        val id = nextId++
        entries.add(entry.copy(id = id))
        publishLocked()
        id
    }

    override fun observe(limit: Int): Flow<List<DownloadLogEntry>> {
        require(limit >= 1) { "The limit must be 1 or more: $limit" }
        return flow.map { it.take(limit) }
    }

    override suspend fun purgeBefore(cutoffMs: Long): Int = synchronized(lock) {
        val before = entries.size
        entries.removeAll { it.tsMs < cutoffMs }
        val removed = before - entries.size
        if (removed > 0) publishLocked()
        removed
    }

    private fun publishLocked() {
        flow.value = entries.sortedWith(compareByDescending<DownloadLogEntry> { it.tsMs }.thenByDescending { it.id })
    }
}

/**
 * An in-memory [PolicyStateStore]. It is thread-safe.
 *
 * [observe] lists the states by SIM slot index and emits the current list at once, then after each
 * change. [replaceDesired] refuses a list with two entries for the same SIM and feature with
 * [IllegalArgumentException] and keeps the old entries, as a failed transaction would.
 */
public class FakePolicyStateStore : PolicyStateStore {
    private val lock = Any()
    private val states = LinkedHashMap<SimSlot, PolicyState>()
    private var desiredEntries: List<DesiredStateEntry> = emptyList()
    private val flow = MutableStateFlow<List<PolicyState>>(emptyList())

    override suspend fun get(sim: SimSlot): PolicyState? = synchronized(lock) { states[sim] }

    override suspend fun put(state: PolicyState) {
        synchronized(lock) {
            states[state.sim] = state
            flow.value = states.values.sortedBy { it.sim.index }
        }
    }

    override fun observe(): Flow<List<PolicyState>> = flow.asStateFlow()

    override suspend fun desired(): List<DesiredStateEntry> = synchronized(lock) { desiredEntries }

    override suspend fun replaceDesired(entries: List<DesiredStateEntry>) {
        val keys = entries.map { it.sim to it.featureId }
        require(keys.toSet().size == keys.size) { "Two desired entries name the same SIM and feature" }
        synchronized(lock) { desiredEntries = entries.toList() }
    }
}

/**
 * An in-memory [TowerStore]. It is thread-safe.
 *
 * A tower is keyed by network type, MCC, MNC, area and cell ID. [upsertAll] replaces a tower with
 * the same key and keeps its ID; a new tower gets the next ID (1, 2, ...). [queryBox] lists the
 * towers with a position in the box, by ID.
 */
public class FakeTowerStore : TowerStore {
    private data class Key(val radio: NetType, val mcc: Int, val mnc: Int, val area: Long, val cid: Long)

    private val lock = Any()
    private val towers = LinkedHashMap<Key, TowerRecord>()
    private var nextId = 1L

    override suspend fun get(radio: NetType, mcc: Int, mnc: Int, area: Long, cid: Long): TowerRecord? =
        synchronized(lock) { towers[Key(radio, mcc, mnc, area, cid)] }

    override suspend fun queryBox(box: GeoBox, limit: Int): List<TowerRecord> {
        require(limit >= 1) { "The limit must be 1 or more: $limit" }
        return synchronized(lock) {
            towers.values
                .filter { t ->
                    val lat = t.lat
                    val lon = t.lon
                    lat != null && lon != null && box.contains(lat, lon)
                }
                .sortedBy { it.id }
                .take(limit)
        }
    }

    override suspend fun upsertAll(records: List<TowerRecord>) {
        synchronized(lock) {
            for (record in records) {
                val key = Key(record.radio, record.mcc, record.mnc, record.area, record.cid)
                val id = towers[key]?.id ?: nextId++
                towers[key] = record.copy(id = id)
            }
        }
    }

    override suspend fun count(): Long = synchronized(lock) { towers.size.toLong() }

    private val database = LinkedHashMap<Key, TowerRecord>()
    private var databaseReads = 0

    /** Adds a row of downloaded cell data. [databasePosition] answers from these rows only. */
    public fun putDatabaseRecord(record: TowerRecord) {
        synchronized(lock) { database[Key(record.radio, record.mcc, record.mnc, record.area, record.cid)] = record }
    }

    /** How many batch calls ([getAll] and [databasePositions]) the store answered, to test that a list batches. */
    public val batchCalls: Int get() = synchronized(lock) { databaseReads }

    override suspend fun databasePosition(radio: NetType, mcc: Int, mnc: Int, area: Long, cid: Long): TowerRecord? =
        synchronized(lock) { database[Key(radio, mcc, mnc, area, cid)]?.takeIf { it.lat != null && it.lon != null } }

    override suspend fun getAll(keys: Collection<TowerKey>): Map<TowerKey, TowerRecord> {
        synchronized(lock) { databaseReads++ }
        return super.getAll(keys)
    }

    override suspend fun databasePositions(keys: Collection<TowerKey>): Map<TowerKey, TowerRecord> {
        synchronized(lock) { databaseReads++ }
        return super.databasePositions(keys)
    }
}

/**
 * An in-memory [TwoGPresenceStore]. It is thread-safe.
 *
 * [markDay] counts each day once per network and place, keeps `sibGeranSeen` once set and widens
 * the first and last day. A day before the epoch is refused with [IllegalArgumentException].
 */
public class FakeTwoGPresenceStore : TwoGPresenceStore {
    private data class Key(val plmn: String, val placeKey: String)

    private val lock = Any()
    private val records = LinkedHashMap<Key, TwoGPresenceRecord>()
    private val days = HashMap<Key, MutableSet<Long>>()

    override suspend fun get(plmn: String, placeKey: String): TwoGPresenceRecord? =
        synchronized(lock) { records[Key(plmn, placeKey)] }

    override suspend fun forPlace(placeKey: String): List<TwoGPresenceRecord> =
        synchronized(lock) { records.values.filter { it.placeKey == placeKey } }

    override suspend fun markDay(plmn: String, placeKey: String, day: Long, sibGeranSeen: Boolean): TwoGPresenceRecord {
        require(day >= 0) { "A day cannot be before the epoch: $day" }
        return synchronized(lock) {
            val key = Key(plmn, placeKey)
            val seen = days[key].orEmpty()
            val old = records[key]
            // Build the record first: its checks may refuse the values, and then nothing changes.
            val next = TwoGPresenceRecord(
                plmn = plmn,
                placeKey = placeKey,
                daysSeen = if (day in seen) seen.size else seen.size + 1,
                firstDay = minOf(old?.firstDay ?: day, day),
                lastDay = maxOf(old?.lastDay ?: day, day),
                sibGeranSeen = (old?.sibGeranSeen ?: false) || sibGeranSeen,
                lastIncidentMs = old?.lastIncidentMs,
            )
            days.getOrPut(key) { HashSet() }.add(day)
            records[key] = next
            next
        }
    }

    override suspend fun markIncident(plmn: String, placeKey: String, atMs: Long) {
        synchronized(lock) {
            val key = Key(plmn, placeKey)
            val old = records[key] ?: return
            records[key] = old.copy(lastIncidentMs = atMs)
        }
    }
}

/**
 * An in-memory [WifiFamiliarStore]. It is thread-safe.
 *
 * [markDay] counts each day once per access point, keeps the newest network hash and widens the
 * first and last day. [purgeUnseenSince] removes the records whose last day is before the given
 * day. A day before the epoch is refused with [IllegalArgumentException].
 */
public class FakeWifiFamiliarStore : WifiFamiliarStore {
    private val lock = Any()
    private val records = LinkedHashMap<String, WifiFamiliarRecord>()
    private val days = HashMap<String, MutableSet<Long>>()

    override suspend fun get(bssidHash: String): WifiFamiliarRecord? = synchronized(lock) { records[bssidHash] }

    override suspend fun markDay(bssidHash: String, ssidHash: String, day: Long): WifiFamiliarRecord {
        require(day >= 0) { "A day cannot be before the epoch: $day" }
        return synchronized(lock) {
            val seen = days[bssidHash].orEmpty()
            val old = records[bssidHash]
            // Build the record first: its checks may refuse the values, and then nothing changes.
            val next = WifiFamiliarRecord(
                bssidHash = bssidHash,
                ssidHash = ssidHash,
                daysSeen = if (day in seen) seen.size else seen.size + 1,
                firstDay = minOf(old?.firstDay ?: day, day),
                lastDay = maxOf(old?.lastDay ?: day, day),
            )
            days.getOrPut(bssidHash) { HashSet() }.add(day)
            records[bssidHash] = next
            next
        }
    }

    override suspend fun purgeUnseenSince(day: Long): Int = synchronized(lock) {
        val doomed = records.values.filter { it.lastDay < day }.map { it.bssidHash }
        doomed.forEach {
            records.remove(it)
            days.remove(it)
        }
        doomed.size
    }
}
