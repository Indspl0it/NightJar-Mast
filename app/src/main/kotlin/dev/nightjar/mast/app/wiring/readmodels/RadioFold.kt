package dev.nightjar.mast.app.wiring.readmodels

import dev.nightjar.mast.core.api.model.CellKeys
import dev.nightjar.mast.core.api.model.entity.CellSample
import dev.nightjar.mast.core.api.read.ComponentCarrier
import dev.nightjar.mast.core.api.read.NeighbourCell
import dev.nightjar.mast.core.api.read.RadioLive
import dev.nightjar.mast.core.api.read.TowerRef
import dev.nightjar.mast.dal.api.plugin.SimSlot
import nightjar.contract.v1.CellObserved
import nightjar.contract.v1.CipherAlg
import nightjar.contract.v1.NetType
import nightjar.contract.v1.NormalizedEvent
import nightjar.contract.v1.RegistrationState

/**
 * Folds normalized events into the live radio state of each SIM: the serving cell, the
 * neighbours, the network type, the encryption seen last and whether the SIM has service.
 *
 * Only the serving cell, registration and security mode events change the state; all other
 * events are ignored. The fold is bounded: at most [MAX_SIMS] SIMs and [MAX_NEIGHBOURS]
 * neighbours per SIM, and a neighbour not reported for [NEIGHBOUR_TTL_MS] is dropped.
 *
 * Unknown stays unknown: no report means no serving cell, a security mode event with neither the
 * ciphering flag nor an algorithm leaves encryption unknown, and a network type that is not set is null.
 *
 * Not thread safe: one collector owns it.
 */
class RadioFold {
    private class SimState {
        var serving: CellObserved? = null
        var servingAtMs: Long = 0L
        var updatedMs: Long = 0L
        var encrypted: Boolean? = null
        var registration: RegistrationState.State? = null
        var registrationNetType: NetType? = null
        val neighbours = LinkedHashMap<String, Pair<CellObserved, Long>>()
    }

    private val sims = LinkedHashMap<Int, SimState>()

    /** The SIM slots seen so far, in slot order. */
    val slots: List<SimSlot> get() = sims.keys.sorted().map(::SimSlot)

    /** Applies [event]. Returns true when the state of a SIM changed. [nowMs] stamps events without a wall time. */
    fun apply(event: NormalizedEvent, nowMs: Long): Boolean {
        if (event.sim < 0) return false
        val atMs = if (event.ts_wall_ms > 0) event.ts_wall_ms else nowMs
        event.cell_observed?.let { return onCell(event.sim, it, atMs) }
        event.registration_state?.let { reg ->
            val sim = simState(event.sim)
            sim.registration = reg.state
            sim.registrationNetType = reg.net_type.takeIf { known(it) }
            sim.updatedMs = maxOf(sim.updatedMs, atMs)
            return true
        }
        event.security_mode_observed?.let { mode ->
            val on = mode.ciphering_on ?: cipherOn(mode.enc_alg) ?: return false
            val sim = simState(event.sim)
            sim.encrypted = on
            sim.updatedMs = maxOf(sim.updatedMs, atMs)
            return true
        }
        return false
    }

    /**
     * Whether a ciphering algorithm that the network chose means ciphering on. Only a radio of the
     * 2G and 3G family names a flag; 4G and 5G name the algorithm (the null algorithms EEA0, NEA0,
     * A5/0, GEA0 and UEA0 mean off). An algorithm that is not set or not signalled is unknown (null).
     */
    private fun cipherOn(alg: CipherAlg): Boolean? = when (alg) {
        CipherAlg.CIPHER_ALG_UNSPECIFIED, CipherAlg.CIPHER_ALG_NOT_SIGNALLED -> null
        CipherAlg.CIPHER_ALG_EEA0, CipherAlg.CIPHER_ALG_NEA0, CipherAlg.CIPHER_ALG_A5_0,
        CipherAlg.CIPHER_ALG_GEA0, CipherAlg.CIPHER_ALG_UEA0,
        -> false
        else -> true
    }

    private fun onCell(slot: Int, cell: CellObserved, atMs: Long): Boolean {
        val sim = simState(slot)
        if (cell.serving || cell.registered) {
            sim.serving = cell
            sim.servingAtMs = atMs
            // The serving cell is not also a neighbour, even when an older report listed it as one.
            cell.cell?.let(CellKeys::fromProto)?.let { sim.neighbours.remove(it) }
        } else {
            val key = cell.cell?.let(CellKeys::fromProto) ?: return false
            sim.neighbours.remove(key)
            sim.neighbours[key] = cell to atMs
            while (sim.neighbours.size > MAX_NEIGHBOURS) sim.neighbours.remove(sim.neighbours.keys.first())
        }
        sim.updatedMs = maxOf(sim.updatedMs, atMs)
        return true
    }

    private fun simState(slot: Int): SimState {
        sims[slot]?.let { return it }
        while (sims.size >= MAX_SIMS) sims.remove(sims.keys.first())
        return SimState().also { sims[slot] = it }
    }

    /**
     * A short text of each SIM for the log: the serving network type, the registration state, the
     * network type of the registration and whether neighbour cells were seen, as neighbour events or
     * as the neighbour count of the serving cell report. It carries no cell identity, so it changes
     * only when a type or a state changes.
     */
    fun summary(): String = sims.entries.sortedBy { it.key }.joinToString("; ") { (slot, state) ->
        val serving = state.serving?.cell?.net_type?.name ?: "none"
        val seen = state.neighbours.isNotEmpty() || (state.serving?.neighbour_count ?: 0) > 0
        "SIM ${slot + 1}: serving=$serving registration=${state.registration ?: "none"} " +
            "type=${state.registrationNetType?.name ?: "none"} " +
            "neighbours=${if (seen) "yes" else "no"}"
    }

    /** True when the SIM has service now, false when it reported no service, null when unknown. */
    fun inService(sim: SimSlot): Boolean? = when (sims[sim.index]?.registration) {
        RegistrationState.State.STATE_REGISTERED_HOME,
        RegistrationState.State.STATE_REGISTERED_ROAMING,
        RegistrationState.State.STATE_CONNECTED,
        RegistrationState.State.STATE_IDLE,
        -> true
        RegistrationState.State.STATE_SEARCHING,
        RegistrationState.State.STATE_DENIED,
        RegistrationState.State.STATE_LIMITED_SERVICE,
        RegistrationState.State.STATE_EMERGENCY_ONLY,
        RegistrationState.State.STATE_NO_SERVICE,
        RegistrationState.State.STATE_DEREGISTERED,
        RegistrationState.State.STATE_DISCONNECTED,
        -> false
        null, RegistrationState.State.STATE_UNSPECIFIED -> sims[sim.index]?.serving?.let { true }
    }

    /** The network type of the SIM now, or null when unknown. */
    fun netType(sim: SimSlot): NetType? {
        val state = sims[sim.index] ?: return null
        return state.serving?.cell?.net_type?.takeIf { known(it) } ?: state.registrationNetType
    }

    /** The live state of [sim], or null when nothing was reported for it. */
    fun live(sim: SimSlot, nowMs: Long, staleAfterMs: Long): RadioLive? {
        if (sim.isDevice) return null
        val state = sims[sim.index] ?: return null
        val serving = state.serving
        val servingKey = serving?.cell?.let(CellKeys::fromProto)
        val servingType = serving?.cell?.net_type?.takeIf { known(it) }
        val sample = if (serving != null && servingType != null) sampleOf(sim, serving, servingType, servingKey, state.servingAtMs) else null
        val carriers = if (serving != null && servingType != null) {
            listOf(
                ComponentCarrier(
                    netType = servingType,
                    band = serving.cell?.band?.ifBlank { null },
                    arfcn = serving.cell?.arfcn?.takeIf { it >= 0 },
                    bandwidthKhz = serving.bandwidth_khz?.toInt()?.takeIf { it > 0 },
                    primary = true,
                ),
            )
        } else {
            emptyList()
        }
        val neighbours = state.neighbours.entries
            .filter { (_, value) -> nowMs - value.second <= NEIGHBOUR_TTL_MS }
            .mapNotNull { (key, value) -> neighbourOf(key, value.first) }
        // The serving cell carries the neighbour count of its whole cell report. A neighbour whose
        // values do not change is reported once only, so the list alone can be shorter than the report.
        val neighbourCount = serving?.let { maxOf(it.neighbour_count.coerceAtLeast(0), neighbours.size) }
        val carrier = serving?.operator_long?.ifBlank { null } ?: serving?.operator_short?.ifBlank { null }
        return RadioLive(
            sim = sim,
            carrierName = carrier,
            serving = sample,
            tower = servingKey?.let { towerRef(it, servingType) },
            encrypted = state.encrypted,
            carriers = carriers,
            neighbours = neighbours,
            updatedMs = state.updatedMs.coerceAtLeast(0L),
            stale = nowMs - state.updatedMs > staleAfterMs,
            neighbourCount = neighbourCount,
        )
    }

    private fun neighbourOf(key: String, cell: CellObserved): NeighbourCell? {
        val type = cell.cell?.net_type?.takeIf { known(it) } ?: return null
        return NeighbourCell(
            netType = type,
            band = cell.cell?.band?.ifBlank { null },
            arfcn = cell.cell?.arfcn,
            pci = cell.cell?.pci,
            rsrp = signal(cell.rsrp),
            tower = towerRef(key, type),
        )
    }

    companion object {
        const val MAX_SIMS: Int = 8
        const val MAX_NEIGHBOURS: Int = 32
        const val NEIGHBOUR_TTL_MS: Long = 60_000L
        private const val ABSENT: Int = Int.MIN_VALUE
        private const val UINT32_MASK: Long = 0xFFFF_FFFFL

        /** A network type that is set and is not "unspecified". */
        fun known(type: NetType): Boolean = type != NetType.NET_TYPE_UNSPECIFIED

        /** A signal value, or null for the "absent" marker. */
        fun signal(value: Int): Double? = if (value == ABSENT) null else value.toDouble()

        /** A tower reference for [key], or null when the key does not match [type]. Trust is not known here. */
        fun towerRef(key: String, type: NetType?): TowerRef? {
            if (type == null || !CellKeys.isValid(key)) return null
            if (CellKeys.netTypeOf(key) != CellKeys.netTypeKey(type)) return null
            return TowerRef(cellKey = key, netType = type)
        }

        internal fun sampleOf(sim: SimSlot, cell: CellObserved, type: NetType, key: String?, atMs: Long): CellSample =
            CellSample(
                tsMs = atMs.coerceAtLeast(0L),
                sim = sim,
                netType = type,
                band = cell.cell?.band?.ifBlank { null },
                arfcn = cell.cell?.arfcn,
                pci = cell.cell?.pci,
                cellKey = key,
                tac = cell.cell?.takeIf { it.mcc.isNotEmpty() }?.let { it.tac_or_lac.toLong() and UINT32_MASK },
                rsrp = signal(cell.rsrp),
                rsrq = signal(cell.rsrq),
                sinr = signal(cell.sinr),
                ta = cell.timing_advance,
                screenOn = true,
            )
    }
}
