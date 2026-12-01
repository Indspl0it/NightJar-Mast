package dev.nightjar.mast.context.travel

import dev.nightjar.mast.context.state.ContextRecords
import dev.nightjar.mast.context.state.freshOrNull
import dev.nightjar.mast.context.twog.OwnFix
import dev.nightjar.mast.context.twog.OwnPositionSource
import dev.nightjar.mast.dal.api.plugin.SimSlot
import kotlinx.coroutines.CancellationException
import nightjar.contract.v1.IdentityType
import nightjar.contract.v1.NormalizedEvent
import nightjar.contract.v1.RegistrationState
import kotlin.math.abs
import kotlin.math.asin
import kotlin.math.cos
import kotlin.math.min
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * The open arrival window.
 *
 * @property openedNs the elapsed time when service returned.
 * @property untilNs the end of the window.
 */
data class Arrival(
    val openedNs: Long,
    val untilNs: Long,
    val mcc: String,
    val reason: ArrivalReason,
    val distanceKm: Int?,
    val offMinutes: Long,
)

/**
 * The travel state for the status screen.
 *
 * @property onBoard the SIM slots on a network of an aircraft or a ship. The status check list
 *   shows "On-board network" ([STATUS_ON_BOARD_KEY]) for them.
 * @property arrival the open arrival window, or null.
 * @property border the SIM slots on a foreign network while the phone is in the home country.
 */
data class TravelStatus(val onBoard: Set<SimSlot>, val arrival: Arrival?, val border: Set<SimSlot>) {
    companion object {
        const val STATUS_ON_BOARD_KEY: String = "travel_status_on_board"
        const val STATUS_ON_BOARD_DETAIL_KEY: String = "travel_status_on_board_detail"
    }
}

/**
 * Knows when the phone travelled: a flight landing, a border crossing or a network on an aircraft
 * or a ship. The travel gates read it.
 *
 * Arrival: after airplane mode or no service for at least [TravelTiming.MIN_OFF_NS], service
 * returns on a different mobile country code, or at least [TravelTiming.MIN_DISTANCE_KM] from the
 * last position fix before the gap. Then the arrival window opens for
 * [TravelTiming.ARRIVAL_WINDOW_NS] on each SIM, because the phone moved and not one SIM, and one
 * "Arrived" entry goes to the timeline. A registration on an on-board network (mobile country code
 * [TravelTiming.ON_BOARD_MCC]) does not end the gap: the phone is still in the air or at sea.
 * When the country is the same and no new fix is there yet, the distance check waits up to
 * [TravelTiming.FIX_WAIT_NS] for one; [refresh] tries again.
 *
 * Border: a SIM on a foreign network while the current fix is inside the home country. The
 * country check uses [HomeCountryArea] when bound, else a fix within
 * [TravelTiming.BORDER_RADIUS_KM] of a fix that the phone took on its home network in the last
 * day. Then tower trust checks stay off for that SIM ([towerChecksSkipped]).
 *
 * Positions are read only when Use location is on. They stay in memory and never go into a gate
 * result or a timeline entry. Call [onEvent] for each normalized event and [refresh] about once a
 * minute. The gate reads ([arrivalAt], [onBoard], [status]) read only memory and are safe from any
 * thread.
 */
@Suppress("TooManyFunctions")
class TravelContext(
    private val records: ContextRecords,
    private val positions: OwnPositionSource?,
    private val timeline: ArrivalTimeline?,
    private val wallMs: () -> Long,
    private val places: ArrivalPlaceNamer = ArrivalPlaceNamer.NONE,
    private val homeArea: HomeCountryArea? = null,
) {
    private val lock = Any()
    private val sims = HashMap<SimSlot, SimTravel>()
    private var arrival: Arrival? = null
    private var seenEvent = false
    /** The latest fix taken on a home network, by home mobile country code. */
    private val homeAnchors = HashMap<String, OwnFix>()

    /** The count of timeline writes that failed. */
    @Volatile
    var timelineFailures: Long = 0L
        private set

    /** Applies one normalized event. */
    suspend fun onEvent(event: NormalizedEvent) {
        val at = event.ts_elapsed_ns
        val wall = event.ts_wall_ms.takeIf { it > 0L } ?: wallMs()
        synchronized(lock) { seenEvent = true }
        val power = event.radio_power_changed
        if (power != null) {
            if (power.airplane_mode || !power.radio_on) goOff(slotsOf(event.sim), at, wall, onBoardMcc = false)
            return
        }
        if (event.sim < 0) return
        val sim = SimSlot(event.sim)
        event.identity_requested?.let { request ->
            if (request.identity_type == IdentityType.IDENTITY_TYPE_IMSI) addIdentityRequest(sim, at)
            return
        }
        event.cell_observed?.let { cell ->
            // The phone camps on a serving cell before it attaches, and the attach can ask for the
            // identity. So the camp already ends the gap: the gate is open for that request.
            val mcc = cell.cell?.mcc?.takeIf(::validMcc)
            if (cell.serving && mcc != null) servedBy(sim, mcc, at, wall)
            return
        }
        val registration = event.registration_state ?: return
        when (registration.state) {
            in LOSS -> goOff(listOf(sim), at, wall, onBoardMcc = false)
            in REGISTERED -> registration.plmn_mcc.takeIf(::validMcc)?.let { servedBy(sim, it, at, wall) }
            else -> Unit
        }
    }

    private suspend fun servedBy(sim: SimSlot, mcc: String, at: Long, wall: Long) {
        if (mcc == TravelTiming.ON_BOARD_MCC) {
            goOff(listOf(sim), at, wall, onBoardMcc = true)
        } else {
            onService(sim, mcc, at, wall)
        }
    }

    /**
     * Tries the waiting distance checks again, drops those past their time, and updates the home
     * fix and the border state. Call it about once a minute.
     */
    suspend fun refresh(nowElapsedNs: Long) {
        val nowWall = wallMs()
        val fix = currentFix(nowWall)
        val waiting = synchronized(lock) {
            sims.values.mapNotNull { state ->
                val check = state.waiting ?: return@mapNotNull null
                if (nowElapsedNs > check.deadlineNs) {
                    state.waiting = null
                    null
                } else {
                    check
                }
            }
        }
        for (check in waiting) {
            when (val result = distanceCheck(check, fix)) {
                is Distance.Far -> {
                    clearWaiting(check.sim)
                    open(check, ArrivalReason.FAR_AWAY, result.km, fix)
                }
                Distance.Near, Distance.NoBase -> clearWaiting(check.sim)
                Distance.NoFix -> Unit
            }
        }
        updateBorder(fix, nowWall, nowElapsedNs)
    }

    /** The arrival window that covers [atElapsedNs], or null. */
    fun arrivalAt(atElapsedNs: Long): Arrival? = synchronized(lock) {
        arrival?.takeIf { atElapsedNs in (it.openedNs - TravelTiming.CLOCK_SKEW_NS)..it.untilNs }
    }

    /** True when any event was seen, so the travel state is known. */
    fun known(): Boolean = synchronized(lock) { seenEvent }

    /**
     * True when an IMSI identity request of [sim] at [atElapsedNs] is not the first one in the
     * open arrival window. Only the first one is normal after a landing.
     */
    fun repeatedIdentityRequestAt(sim: SimSlot, atElapsedNs: Long): Boolean = synchronized(lock) {
        val window = arrival ?: return@synchronized false
        val from = window.openedNs - TravelTiming.CLOCK_SKEW_NS
        val requests = sims[sim]?.identityRequests.orEmpty().filter { it >= from }
        val first = requests.minOrNull() ?: return@synchronized false
        requests.any { abs(it - atElapsedNs) <= TravelTiming.SAME_MOMENT_NS && it != first }
    }

    /**
     * True when [sim] is on a network of an aircraft or a ship at [atElapsedNs]. Familiar-cell,
     * distance and neighbour checks skip such a network.
     */
    fun onBoard(sim: SimSlot, atElapsedNs: Long): Boolean? {
        val serving = records.record(sim)?.value?.servingPlmn?.freshOrNull(atElapsedNs)
        if (serving != null) return serving.mcc == TravelTiming.ON_BOARD_MCC
        return synchronized(lock) { sims[sim]?.servingMcc }?.let { it == TravelTiming.ON_BOARD_MCC }
    }

    /** True when [sim] camps on a foreign network while the phone is in the home country. */
    fun borderCamping(sim: SimSlot): Boolean = synchronized(lock) { sims[sim]?.border == true }

    /**
     * True when tower trust checks (familiar cells, distance, neighbours, untrusted tower) must
     * not run for [sim]: on an on-board network or at a border.
     */
    fun towerChecksSkipped(sim: SimSlot, atElapsedNs: Long): Boolean =
        onBoard(sim, atElapsedNs) == true || borderCamping(sim)

    /** The travel state for the status screen. */
    fun status(atElapsedNs: Long): TravelStatus {
        val slots = synchronized(lock) { (records.slots + sims.keys).toSet() }
        return TravelStatus(
            onBoard = slots.filterTo(LinkedHashSet()) { onBoard(it, atElapsedNs) == true },
            arrival = arrivalAt(atElapsedNs),
            border = slots.filterTo(LinkedHashSet()) { borderCamping(it) },
        )
    }

    private suspend fun goOff(slots: List<SimSlot>, at: Long, wall: Long, onBoardMcc: Boolean) {
        val needFix = synchronized(lock) { slots.any { stateOf(it).offSinceNs == null } }
        val fix = if (needFix) currentFix(wall, maxAgeMs = Long.MAX_VALUE) else null
        synchronized(lock) {
            for (sim in slots) {
                val state = stateOf(sim)
                if (onBoardMcc) state.servingMcc = TravelTiming.ON_BOARD_MCC
                if (state.offSinceNs != null) continue
                state.offSinceNs = at
                state.offSinceWallMs = wall
                state.mccBeforeOff = state.lastGroundMcc
                state.fixBeforeOff = fix
                state.waiting = null
            }
        }
    }

    private suspend fun onService(sim: SimSlot, mcc: String, at: Long, wall: Long) {
        val check = synchronized(lock) {
            val state = stateOf(sim)
            state.servingMcc = mcc
            state.lastGroundMcc = mcc
            val off = state.offSinceNs ?: return@synchronized null
            state.offSinceNs = null
            val gap = at - off
            if (gap < TravelTiming.MIN_OFF_NS) return@synchronized null
            Return(
                sim = sim,
                atNs = at,
                atWallMs = wall,
                offWallMs = state.offSinceWallMs ?: wall,
                offMinutes = gap / TravelTiming.MINUTE_NS,
                mccBefore = state.mccBeforeOff,
                mcc = mcc,
                fixBefore = state.fixBeforeOff,
                deadlineNs = at + TravelTiming.FIX_WAIT_NS,
            )
        } ?: return
        if (check.mccBefore != null && check.mccBefore != mcc) {
            open(check, ArrivalReason.NEW_COUNTRY, null, currentFix(wall))
            return
        }
        val fix = currentFix(wall)
        when (val result = distanceCheck(check, fix)) {
            is Distance.Far -> open(check, ArrivalReason.FAR_AWAY, result.km, fix)
            Distance.NoFix -> synchronized(lock) { stateOf(sim).waiting = check }
            Distance.Near, Distance.NoBase -> Unit
        }
    }

    private fun distanceCheck(check: Return, fix: OwnFix?): Distance {
        val before = check.fixBefore ?: return Distance.NoBase
        val after = fix?.takeIf { it.tsMs > before.tsMs && it.tsMs >= check.offWallMs } ?: return Distance.NoFix
        val km = distanceKm(before, after)
        return if (km >= TravelTiming.MIN_DISTANCE_KM) Distance.Far(km.toInt()) else Distance.Near
    }

    private suspend fun open(check: Return, reason: ArrivalReason, km: Int?, fix: OwnFix?) {
        val opened = synchronized(lock) {
            val current = arrival
            if (current != null && check.atNs in current.openedNs..current.untilNs) return@synchronized null
            val next = Arrival(
                openedNs = check.atNs,
                untilNs = check.atNs + TravelTiming.ARRIVAL_WINDOW_NS,
                mcc = check.mcc,
                reason = reason,
                distanceKm = km,
                offMinutes = check.offMinutes,
            )
            arrival = next
            sims.values.forEach { it.identityRequests.clear() }
            next
        } ?: return
        val sink = timeline ?: return
        try {
            val place = places.name(opened.mcc, fix)?.takeIf { it.isNotBlank() }
            sink.record(
                ArrivalEntry(
                    sim = check.sim,
                    atWallMs = check.atWallMs,
                    atElapsedNs = check.atNs,
                    mcc = opened.mcc,
                    placeName = place,
                    reason = reason,
                    offMinutes = opened.offMinutes,
                ),
            )
        } catch (e: CancellationException) {
            throw e
        } catch (@Suppress("TooGenericExceptionCaught") e: Exception) {
            timelineFailures = if (timelineFailures == Long.MAX_VALUE) timelineFailures else timelineFailures + 1
        }
    }

    private fun addIdentityRequest(sim: SimSlot, at: Long) = synchronized(lock) {
        val list = stateOf(sim).identityRequests
        list += at
        list.sort()
        // Keep the first request: it is the one that the window allows.
        while (list.size > TravelTiming.MAX_IDENTITY_REQUESTS) list.removeAt(1)
    }

    private fun clearWaiting(sim: SimSlot) = synchronized(lock) { sims[sim]?.waiting = null }

    private suspend fun updateBorder(fix: OwnFix?, nowWall: Long, nowNs: Long) {
        val slots = synchronized(lock) { (records.slots + sims.keys).toSet() }
        for (sim in slots) {
            val home = records.record(sim)?.value?.homePlmn?.mcc
            val serving = records.record(sim)?.value?.servingPlmn?.freshOrNull(nowNs)?.mcc
                ?: synchronized(lock) { sims[sim]?.servingMcc }
            if (home != null && serving == home && fix != null) synchronized(lock) { homeAnchors[home] = fix }
            val border = when {
                home == null || serving == null || fix == null -> false
                serving == home || serving == TravelTiming.ON_BOARD_MCC -> false
                else -> insideHome(fix, home, nowWall)
            }
            synchronized(lock) { stateOf(sim).border = border }
        }
    }

    private suspend fun insideHome(fix: OwnFix, homeMcc: String, nowWall: Long): Boolean {
        val area = homeArea
        if (area != null) {
            val answer = try {
                area.inside(fix, homeMcc)
            } catch (e: CancellationException) {
                throw e
            } catch (@Suppress("TooGenericExceptionCaught") e: Exception) {
                null
            }
            if (answer != null) return answer
        }
        val anchor = synchronized(lock) { homeAnchors[homeMcc] } ?: return false
        if (nowWall - anchor.tsMs > TravelTiming.HOME_ANCHOR_MAX_AGE_MS) return false
        return distanceKm(anchor, fix) <= TravelTiming.BORDER_RADIUS_KM
    }

    /** The latest fix not older than [maxAgeMs], or null. Use location off gives null. */
    private suspend fun currentFix(nowWall: Long, maxAgeMs: Long = TravelTiming.MAX_FIX_AGE_MS): OwnFix? {
        val source = positions ?: return null
        val fix = try {
            if (!source.locationUseOn()) return null
            source.latestFix()
        } catch (e: CancellationException) {
            throw e
        } catch (@Suppress("TooGenericExceptionCaught") e: Exception) {
            null
        } ?: return null
        if (!validFix(fix)) return null
        val age = nowWall - fix.tsMs
        return fix.takeIf { age >= -TravelTiming.CLOCK_SKEW_NS / 1_000_000L && age <= maxAgeMs }
    }

    private fun stateOf(sim: SimSlot): SimTravel = sims.getOrPut(sim) { SimTravel() }

    private fun slotsOf(sim: Int): List<SimSlot> =
        if (sim >= 0) listOf(SimSlot(sim)) else (records.slots + sims.keys).distinct()

    private class SimTravel {
        var offSinceNs: Long? = null
        var offSinceWallMs: Long? = null
        var mccBeforeOff: String? = null
        var fixBeforeOff: OwnFix? = null
        var lastGroundMcc: String? = null
        var servingMcc: String? = null
        var waiting: Return? = null
        var border: Boolean = false
        val identityRequests: MutableList<Long> = ArrayList()
    }

    private data class Return(
        val sim: SimSlot,
        val atNs: Long,
        val atWallMs: Long,
        val offWallMs: Long,
        val offMinutes: Long,
        val mccBefore: String?,
        val mcc: String,
        val fixBefore: OwnFix?,
        val deadlineNs: Long,
    )

    private sealed interface Distance {
        data class Far(val km: Int) : Distance
        data object Near : Distance
        data object NoFix : Distance
        data object NoBase : Distance
    }

    companion object {
        private const val EARTH_RADIUS_KM = 6371.0

        private val LOSS = setOf(
            RegistrationState.State.STATE_SEARCHING,
            RegistrationState.State.STATE_DENIED,
            RegistrationState.State.STATE_LIMITED_SERVICE,
            RegistrationState.State.STATE_EMERGENCY_ONLY,
            RegistrationState.State.STATE_NO_SERVICE,
            RegistrationState.State.STATE_DEREGISTERED,
        )

        private val REGISTERED = setOf(
            RegistrationState.State.STATE_REGISTERED_HOME,
            RegistrationState.State.STATE_REGISTERED_ROAMING,
            RegistrationState.State.STATE_CONNECTED,
            RegistrationState.State.STATE_IDLE,
        )

        private fun validMcc(mcc: String): Boolean = mcc.length == 3 && mcc.all { it in '0'..'9' }

        private fun validFix(fix: OwnFix): Boolean =
            fix.lat.isFinite() && fix.lon.isFinite() && fix.lat in -90.0..90.0 && fix.lon in -180.0..180.0

        /** The great-circle distance between two fixes, in kilometres. */
        fun distanceKm(a: OwnFix, b: OwnFix): Double {
            val lat1 = Math.toRadians(a.lat)
            val lat2 = Math.toRadians(b.lat)
            val dLat = lat2 - lat1
            val dLon = Math.toRadians(b.lon - a.lon)
            val h = sin(dLat / 2) * sin(dLat / 2) + cos(lat1) * cos(lat2) * sin(dLon / 2) * sin(dLon / 2)
            return 2 * EARTH_RADIUS_KM * asin(min(1.0, sqrt(h)))
        }
    }
}
