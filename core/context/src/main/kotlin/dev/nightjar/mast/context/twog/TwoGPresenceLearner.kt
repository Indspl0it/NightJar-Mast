package dev.nightjar.mast.context.twog

import dev.nightjar.mast.context.state.ContextRecord
import dev.nightjar.mast.context.state.ContextRecords
import dev.nightjar.mast.context.state.freshOrNull
import dev.nightjar.mast.core.api.model.detection.TwoGPresence
import dev.nightjar.mast.core.api.model.detection.Verdict
import dev.nightjar.mast.core.api.model.entity.TwoGPresenceRecord
import dev.nightjar.mast.core.api.read.IncidentChange
import dev.nightjar.mast.core.api.read.IncidentStream
import dev.nightjar.mast.core.api.read.IncidentUpdate
import dev.nightjar.mast.core.api.service.platform.Clock
import dev.nightjar.mast.dal.api.model.Plmn
import dev.nightjar.mast.dal.api.plugin.SimSlot
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import nightjar.contract.v1.NetType
import nightjar.contract.v1.NormalizedEvent
import nightjar.contract.v1.RegistrationState
import nightjar.contract.v1.SecurityState
import java.time.Instant
import java.time.ZoneId
import java.util.concurrent.atomic.AtomicLong

/** How the phone learned that 2G is normal at a place. */
enum class TwoGReason(val id: String) {
    /** A secured LTE cell of the network broadcast 2G neighbours at the place. */
    SIB_GERAN("sib_geran"),

    /** The phone used the network's 2G cells at the place on enough separate days with no incident. */
    DAYS_USED("days_used"),
}

/**
 * The learned 2G state of one network at one place.
 *
 * @property presence [TwoGPresence.TWO_G_NORMAL_HERE] or [TwoGPresence.NOT_LEARNED].
 * @property reason how it was learned, or null when it is not learned.
 * @property daysSeen the counted days of 2G use.
 */
data class TwoGState(val presence: TwoGPresence, val reason: TwoGReason?, val daysSeen: Int) {
    /**
     * The gate evidence: `sib_geran`, or `days_used` with the day count (for example
     * `days_used days_seen=3`), or null when not learned.
     */
    val evidence: String?
        get() = when (reason) {
            TwoGReason.SIB_GERAN -> reason.id
            TwoGReason.DAYS_USED -> "${reason.id} days_seen=$daysSeen"
            null -> null
        }

    companion object {
        /** The state when nothing is learned. */
        val NOT_LEARNED: TwoGState = TwoGState(TwoGPresence.NOT_LEARNED, null, 0)

        /** The state that [record] gives. */
        fun of(record: TwoGPresenceRecord?): TwoGState = when {
            record == null -> NOT_LEARNED
            record.sibGeranSeen -> TwoGState(TwoGPresence.TWO_G_NORMAL_HERE, TwoGReason.SIB_GERAN, record.daysSeen)
            record.daysSeen >= TwoGPresenceLearner.DAYS_TO_LEARN ->
                TwoGState(TwoGPresence.TWO_G_NORMAL_HERE, TwoGReason.DAYS_USED, record.daysSeen)
            else -> TwoGState(TwoGPresence.NOT_LEARNED, null, record.daysSeen)
        }
    }
}

/**
 * Learns on the phone, per serving network (PLMN) and place, whether 2G is normal there. There is
 * no operator or country table, and the user is never asked.
 *
 * - The place key is the geohash-7 cell of the latest own position fix that is at most 10 minutes
 *   old (see [PlaceKeys]). With no such fix, or with Use location off, there is no place key: the
 *   state is not learned and nothing is written.
 * - Rule (a): an LTE cell of the network, camped on with security established, shows 2G neighbours
 *   of the same network at the place: its SIB7, or a framework 2G neighbour with that network's
 *   MCC and MNC. "Security established" is a security state of NAS secure or more. When the
 *   security state is not known (a tier without one), it is registration in service with data
 *   attached on that LTE cell.
 * - Rule (b): the phone used the network's 2G cells at the place on at least [DAYS_TO_LEARN]
 *   separate local days. A day with an incident of Suspicious or Threat at that place does
 *   not count, and the incident time is kept.
 * - Learning never carries over to another network or another place.
 *
 * The learner keeps the state of each SIM's current network and place in [records], so the 2G gate
 * and the `twoGNormalHere()` guard read it from the SIM context. [state] answers for any network and
 * place. Call [onEvent] after the context records applied the event. The rows persist through
 * [store], so the state survives a restart.
 */
class TwoGPresenceLearner(
    private val records: ContextRecords,
    private val store: TwoGPresenceRecords,
    private val position: OwnPositionSource,
    private val clock: Clock,
    private val zone: () -> ZoneId = { ZoneId.systemDefault() },
) {
    private val lock = Mutex()
    private val cache = object : LinkedHashMap<Key, TwoGPresenceRecord?>(16, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<Key, TwoGPresenceRecord?>): Boolean =
            size > MAX_CACHED
    }
    private val dataAttached = HashMap<SimSlot, Boolean>()
    private var placeCache: Pair<Long, String?>? = null
    private val storeFailures = AtomicLong(0L)

    /** How often a read or write of the rows or the position failed. */
    val failures: Long get() = storeFailures.get()

    private data class Key(val plmn: String, val placeKey: String)

    /** The learned state of [plmn] (MCC-MNC text) at [placeKey]. A failed read gives not learned. */
    suspend fun state(plmn: String, placeKey: String): TwoGState =
        lock.withLock { stateOf(Key(plmn, placeKey)) }

    /** The current place key, or null when there is none. */
    suspend fun placeKey(): String? = lock.withLock { currentPlace() }

    /** Learns from [event] and refreshes the SIM's 2G state. Call it after the records applied the event. */
    suspend fun onEvent(event: NormalizedEvent) {
        val sim = event.sim
        if (sim < 0) return
        val slot = SimSlot(sim)
        val nowNs = event.ts_elapsed_ns
        lock.withLock {
            event.registration_state?.let { dataAttached[slot] = it.data_registered }
            val record = records.record(slot)?.value ?: return@withLock
            val place = currentPlace()
            val plmn = record.servingPlmn.freshOrNull(nowNs)
            if (place == null || plmn == null) {
                records.setTwoGPresence(slot, TwoGPresence.NOT_LEARNED, nowNs)
                return@withLock
            }
            val key = Key(plmn.toString(), place)
            if (showsGeranNeighbours(event, record, plmn, nowNs) && securityEstablished(record, slot, nowNs)) {
                safely { learnSibGeran(key) }
            }
            if (usesTwoG(record, nowNs)) safely { countDay(key, today()) }
            records.setTwoGPresence(slot, stateOf(key).presence, nowNs)
        }
    }

    /** Follows the incidents of [stream] until the coroutine is cancelled. */
    suspend fun followIncidents(stream: IncidentStream) {
        stream.updates().collect { onIncident(it) }
    }

    /**
     * Handles one incident change. An open or updated incident of Suspicious or Threat
     * marks its day at the current place for the network of each of its SIMs: that day does not
     * count, and the incident time is kept.
     */
    suspend fun onIncident(update: IncidentUpdate) {
        if (update.change == IncidentChange.CLOSED) return
        val incident = update.incident
        if (incident.verdict.code < Verdict.WORTH_A_LOOK.code) return
        val atMs = incident.startEpochMs
        val nowNs = clock.elapsedNs()
        lock.withLock {
            val place = currentPlace() ?: return@withLock
            val sims = incident.sims.filterNot { it.isDevice }.ifEmpty { records.slots }
            val plmns = sims.mapNotNull { records.record(it)?.value?.servingPlmn.freshOrNull(nowNs) }.distinct()
            plmns.forEach { plmn -> safely { markIncident(Key(plmn.toString(), place), atMs) } }
        }
    }

    // Rules.

    private fun showsGeranNeighbours(event: NormalizedEvent, record: ContextRecord, plmn: Plmn, nowNs: Long): Boolean {
        if (record.netType.freshOrNull(nowNs) != NetType.NET_TYPE_LTE) return false
        event.system_info_observed?.let { info ->
            val sib7 = info.sib.trim().uppercase() == SIB_GERAN
            val listed = info.neighbour_count > 0 || info.neighbour_tacs.isNotEmpty()
            val cell = info.cell
            // The block of another cell, or of a 2G cell, says nothing about the serving LTE cell.
            val ownCell = cell == null ||
                (cell.net_type == NetType.NET_TYPE_LTE && (cell.mcc.isEmpty() || (cell.mcc == plmn.mcc && cell.mnc == plmn.mnc)))
            if (sib7 && listed && ownCell) return true
        }
        event.cell_observed?.let { cell ->
            val key = cell.cell ?: return@let
            // A framework neighbour counts only with the serving network's MCC and MNC.
            if (!cell.serving && key.net_type == NetType.NET_TYPE_GSM && key.mcc == plmn.mcc && key.mnc == plmn.mnc) {
                return true
            }
        }
        return false
    }

    private fun securityEstablished(record: ContextRecord, slot: SimSlot, nowNs: Long): Boolean {
        val security = record.securityState.freshOrNull(nowNs)
        if (security != null) return security.value >= SecurityState.SECURITY_STATE_NAS_SECURE.value
        return inService(record, nowNs) && dataAttached[slot] == true
    }

    private fun usesTwoG(record: ContextRecord, nowNs: Long): Boolean =
        record.netType.freshOrNull(nowNs) == NetType.NET_TYPE_GSM && inService(record, nowNs)

    private fun inService(record: ContextRecord, nowNs: Long): Boolean =
        record.registrationState.freshOrNull(nowNs) in IN_SERVICE

    // Rows.

    private suspend fun learnSibGeran(key: Key) {
        val current = load(key)
        if (current?.sibGeranSeen == true) return
        save((current ?: TwoGPresenceRecord(key.plmn, key.placeKey)).copy(sibGeranSeen = true))
    }

    private suspend fun countDay(key: Key, day: Long) {
        val current = load(key) ?: TwoGPresenceRecord(key.plmn, key.placeKey)
        if (current.lastDay == day) return
        if (current.lastIncidentMs?.let { dayOf(it) } == day) return
        // A day before the last counted day (a clock step back) is not counted again.
        val lastDay = current.lastDay
        if (lastDay != null && day < lastDay) return
        save(
            current.copy(
                daysSeen = current.daysSeen.let { if (it == Int.MAX_VALUE) it else it + 1 },
                firstDay = current.firstDay ?: day,
                lastDay = day,
            ),
        )
    }

    private suspend fun markIncident(key: Key, atMs: Long) {
        val current = load(key) ?: TwoGPresenceRecord(key.plmn, key.placeKey)
        val day = dayOf(atMs)
        val alreadyMarked = current.lastIncidentMs?.let { dayOf(it) } == day
        // The day was counted before the incident: take it back. Each day is taken back once.
        val takeBack = !alreadyMarked && current.lastDay == day && current.daysSeen > 0
        val days = if (takeBack) current.daysSeen - 1 else current.daysSeen
        val next = current.copy(
            daysSeen = days,
            firstDay = if (days == 0) null else current.firstDay,
            lastDay = if (days == 0) null else current.lastDay,
            lastIncidentMs = maxOf(atMs, current.lastIncidentMs ?: Long.MIN_VALUE),
        )
        if (next != current) save(next)
    }

    /** The state of [key]. A failed read gives not learned: an unknown value never removes a warning. */
    private suspend fun stateOf(key: Key): TwoGState = try {
        TwoGState.of(load(key))
    } catch (error: CancellationException) {
        throw error
    } catch (_: Exception) {
        storeFailures.incrementAndGet()
        TwoGState.NOT_LEARNED
    }

    /** The row of [key], from memory or the store. Throws when the read fails: no row is written then. */
    private suspend fun load(key: Key): TwoGPresenceRecord? {
        if (cache.containsKey(key)) return cache[key]
        val record = store.get(key.plmn, key.placeKey)
        cache[key] = record
        return record
    }

    /** Writes [record]. Throws when the write fails, and memory keeps the old value. */
    private suspend fun save(record: TwoGPresenceRecord) {
        store.put(record)
        cache[Key(record.plmn, record.placeKey)] = record
    }

    /** Runs [block] and counts a failure. A failed step changes nothing, so the next event tries again. */
    private suspend fun safely(block: suspend () -> Unit) {
        try {
            block()
        } catch (error: CancellationException) {
            throw error
        } catch (_: Exception) {
            storeFailures.incrementAndGet()
        }
    }

    // Place and day.

    private suspend fun currentPlace(): String? {
        val nowNs = clock.elapsedNs()
        placeCache?.let { (atNs, place) -> if (nowNs >= atNs && nowNs - atNs < PLACE_CACHE_NS) return place }
        val place = try {
            if (!position.locationUseOn()) null else position.latestFix()?.let { PlaceKeys.of(it, clock.wallMs()) }
        } catch (error: CancellationException) {
            throw error
        } catch (_: Exception) {
            // A position that cannot be read gives no place key, and is read again on the next call.
            storeFailures.incrementAndGet()
            return null
        }
        placeCache = nowNs to place
        return place
    }

    private fun today(): Long = dayOf(clock.wallMs())

    private fun dayOf(wallMs: Long): Long = Instant.ofEpochMilli(wallMs).atZone(zone()).toLocalDate().toEpochDay()

    companion object {
        /** The separate days of 2G use that make 2G normal at a place. */
        const val DAYS_TO_LEARN: Int = 3

        /** The rows kept in memory. */
        const val MAX_CACHED: Int = 256

        /** How long a place key is kept before the position is read again. */
        private const val PLACE_CACHE_NS = 30_000_000_000L

        private const val SIB_GERAN = "SIB7"

        private val IN_SERVICE = setOf(
            RegistrationState.State.STATE_REGISTERED_HOME,
            RegistrationState.State.STATE_REGISTERED_ROAMING,
            RegistrationState.State.STATE_CONNECTED,
            RegistrationState.State.STATE_IDLE,
        )
    }
}
