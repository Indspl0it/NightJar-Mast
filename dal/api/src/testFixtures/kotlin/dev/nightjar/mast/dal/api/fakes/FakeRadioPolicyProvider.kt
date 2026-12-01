package dev.nightjar.mast.dal.api.fakes

import dev.nightjar.mast.dal.api.model.BandPreference
import dev.nightjar.mast.dal.api.model.NetTypeReason
import dev.nightjar.mast.dal.api.model.NetTypeSet
import dev.nightjar.mast.dal.api.model.RadioPowerState
import dev.nightjar.mast.dal.api.model.TransparencyState
import dev.nightjar.mast.dal.api.plugin.ControlResult
import dev.nightjar.mast.dal.api.plugin.PluginMeta
import dev.nightjar.mast.dal.api.plugin.RefuseReason
import dev.nightjar.mast.dal.api.plugin.SimSlot
import dev.nightjar.mast.dal.api.plugin.TxnId
import dev.nightjar.mast.dal.api.provider.RadioPolicyProvider
import kotlinx.coroutines.awaitCancellation
import nightjar.contract.v1.CellKey
import nightjar.contract.v1.NetType
import kotlin.time.Duration

/**
 * An in-memory [RadioPolicyProvider] with a state map per SIM.
 *
 * Every change runs these checks in order. A refused or failed change leaves the state unchanged.
 * 1. The journal transaction is valid ([txnCheck]), else [RefuseReason.NO_TXN].
 * 2. The emergency state is not checked.
 * 3. An injected fault, if any, gives its result. [FakeFault.AppliedButReadBackDiffers] instead
 *    applies the change after the check 4 and returns [ControlResult.Failed] with
 *    [READ_BACK_MISMATCH_TEXT].
 * 4. A per-SIM change names a SIM slot in [sims], else [RefuseReason.NOT_AVAILABLE].
 * There is no signalling rate limit: a change is never refused for how often it runs.
 *
 * The allowed network types are kept per [NetTypeReason] layer. [allowedNetTypes] returns the
 * intersection of all layers, as the device does. A per-SIM call with [SimSlot.DEVICE] is a
 * programming error and throws [IllegalArgumentException]. A read for a slot that is not in [sims]
 * returns null where the type allows it, else throws [FakeFaultException].
 *
 * @param sims The SIM slots of the fake device.
 * @param netTypeLayers The original network type layers per SIM. A missing layer sets no limit.
 * @param clockMs The time source for the cell avoid rules, in milliseconds.
 */
public class FakeRadioPolicyProvider(
    public val sims: Set<SimSlot> = setOf(SimSlot(0), SimSlot(1)),
    nullCipherAllowed: Boolean? = true,
    transparency: TransparencyState = TransparencyState(identifierDisclosure = false, securityAlgorithms = false),
    n1Mode: Boolean? = true,
    radioPower: RadioPowerState = RadioPowerState.ON,
    netTypeLayers: Map<SimSlot, Map<NetTypeReason, NetTypeSet>> = emptyMap(),
    private val clockMs: () -> Long = { 0L },
    override val meta: PluginMeta = fakeMeta("fake_radio_policy"),
) : RadioPolicyProvider {
    private val lock = Any()
    private val layers = mutableMapOf<SimSlot, MutableMap<NetTypeReason, NetTypeSet>>()
    private val originalLayers: Map<SimSlot, Map<NetTypeReason, NetTypeSet>> =
        netTypeLayers.mapValues { (_, byReason) -> byReason.toMap() }
    private val n1 = mutableMapOf<SimSlot, Boolean?>()
    private val bands = mutableMapOf<SimSlot, BandPreference>()
    private val avoided = mutableMapOf<SimSlot, MutableMap<CellKey, Long>>()
    private var nullCipher: Boolean? = nullCipherAllowed
    private var transparencyState: TransparencyState = transparency
    private var power: RadioPowerState = radioPower
    private var restarts: Int = 0

    /** The calls on this fake. */
    public val callLog: FakeCallLog = FakeCallLog()

    /** The injected faults, keyed by method name. */
    public val faults: FakeFaults = FakeFaults(METHODS)

    /** The journal check. A transaction that fails it is refused with [RefuseReason.NO_TXN]. */
    @Volatile public var txnCheck: (TxnId) -> Boolean = DEFAULT_TXN_CHECK

    init {
        require(sims.none { it.isDevice }) { "The SIM slots of the fake cannot contain the device-wide slot" }
        require(originalLayers.keys.all { it in sims }) { "Network type layers name a SIM slot that is not in sims" }
        originalLayers.forEach { (sim, byReason) -> layers[sim] = byReason.toMutableMap() }
        sims.forEach { n1[it] = n1Mode }
    }

    /** The network types of one [reason] layer of [sim], or null when the layer sets no limit. */
    public fun netTypeLayer(sim: SimSlot, reason: NetTypeReason): NetTypeSet? =
        synchronized(lock) { layers[sim]?.get(reason) }

    /** The cells that [sim] avoids now, with the end time of each rule in milliseconds. */
    public fun avoidedCells(sim: SimSlot): Map<CellKey, Long> = synchronized(lock) {
        val now = clockMs()
        avoided[sim]?.filterValues { it > now }.orEmpty()
    }

    /** The number of applied modem restarts. */
    public val restartCount: Int
        get() = synchronized(lock) { restarts }

    override suspend fun allowedNetTypes(sim: SimSlot): NetTypeSet {
        callLog.record("allowedNetTypes", sim)
        requireSim(sim)
        throwFault("allowedNetTypes")
        if (sim !in sims) throw FakeFaultException(FakeFault.Unavailable, "allowedNetTypes")
        return synchronized(lock) {
            val all = layers[sim]?.values.orEmpty()
            NetTypeSet(all.fold(ALL_NET_TYPES) { acc, layer -> acc intersect layer.types })
        }
    }

    override suspend fun setAllowedNetTypes(
        sim: SimSlot,
        netTypes: NetTypeSet,
        reason: NetTypeReason,
        txn: TxnId,
    ): ControlResult {
        callLog.record("setAllowedNetTypes", sim, netTypes, reason, txn)
        requireSim(sim)
        val clearing = netTypes.types == ALL_NET_TYPES
        return change("setAllowedNetTypes", txn, sim) {
            val bySim = layers.getOrPut(sim) { mutableMapOf() }
            if (clearing) bySim.remove(reason) else bySim.put(reason, netTypes)
        }
    }

    override suspend fun nullCipherAllowed(): Boolean? {
        callLog.record("nullCipherAllowed")
        if (readFault("nullCipherAllowed")) return null
        return synchronized(lock) { nullCipher }
    }

    override suspend fun setNullCipherAllowed(allowed: Boolean, txn: TxnId): ControlResult {
        callLog.record("setNullCipherAllowed", allowed, txn)
        return change("setNullCipherAllowed", txn, sim = null) {
            nullCipher = allowed
        }
    }

    override suspend fun transparency(): TransparencyState {
        callLog.record("transparency")
        if (readFault("transparency")) return TransparencyState(identifierDisclosure = null, securityAlgorithms = null)
        return synchronized(lock) { transparencyState }
    }

    override suspend fun setTransparency(
        identifierDisclosure: Boolean,
        securityAlgorithms: Boolean,
        txn: TxnId,
    ): ControlResult {
        callLog.record("setTransparency", identifierDisclosure, securityAlgorithms, txn)
        val target = TransparencyState(identifierDisclosure, securityAlgorithms)
        return change("setTransparency", txn, sim = null) {
            transparencyState = target
        }
    }

    override suspend fun n1Mode(sim: SimSlot): Boolean? {
        callLog.record("n1Mode", sim)
        requireSim(sim)
        if (readFault("n1Mode")) return null
        return synchronized(lock) { if (sim in sims) n1[sim] else null }
    }

    override suspend fun setN1Mode(sim: SimSlot, enabled: Boolean, txn: TxnId): ControlResult {
        callLog.record("setN1Mode", sim, enabled, txn)
        requireSim(sim)
        return change("setN1Mode", txn, sim) { n1[sim] = enabled }
    }

    override suspend fun bandPreference(sim: SimSlot): BandPreference {
        callLog.record("bandPreference", sim)
        requireSim(sim)
        throwFault("bandPreference")
        if (sim !in sims) throw FakeFaultException(FakeFault.Unavailable, "bandPreference")
        return synchronized(lock) { bands[sim] ?: BandPreference.UNRESTRICTED }
    }

    override suspend fun setBandPreference(sim: SimSlot, pref: BandPreference, txn: TxnId): ControlResult {
        callLog.record("setBandPreference", sim, pref, txn)
        requireSim(sim)
        return change("setBandPreference", txn, sim) {
            bands[sim] = pref
        }
    }

    override suspend fun radioPower(): RadioPowerState {
        callLog.record("radioPower")
        if (readFault("radioPower")) return RadioPowerState.UNKNOWN
        return synchronized(lock) { power }
    }

    override suspend fun setAirplaneMode(on: Boolean, txn: TxnId): ControlResult {
        callLog.record("setAirplaneMode", on, txn)
        return change("setAirplaneMode", txn, sim = null) {
            power = if (on) RadioPowerState.AIRPLANE_MODE else RadioPowerState.ON
        }
    }

    override suspend fun requestReselection(sim: SimSlot, txn: TxnId): ControlResult {
        callLog.record("requestReselection", sim, txn)
        requireSim(sim)
        return change("requestReselection", txn, sim) {}
    }

    override suspend fun avoidCell(sim: SimSlot, cell: CellKey, duration: Duration, txn: TxnId): ControlResult {
        callLog.record("avoidCell", sim, cell, duration, txn)
        requireSim(sim)
        require(duration.isPositive() && duration.isFinite()) {
            "The avoid duration must be positive and finite: $duration"
        }
        return change("avoidCell", txn, sim) {
            val until = clockMs().saturatingPlus(duration.inWholeMilliseconds)
            avoided.getOrPut(sim) { mutableMapOf() }[cell] = until
        }
    }

    override suspend fun clearAvoidCell(sim: SimSlot, cell: CellKey, txn: TxnId): ControlResult {
        callLog.record("clearAvoidCell", sim, cell, txn)
        requireSim(sim)
        return change("clearAvoidCell", txn, sim) { avoided[sim]?.remove(cell) }
    }

    override suspend fun restartModem(txn: TxnId): ControlResult {
        callLog.record("restartModem", txn)
        return change("restartModem", txn, sim = null) { restarts += 1 }
    }

    private suspend fun change(
        method: String,
        txn: TxnId,
        sim: SimSlot?,
        apply: () -> Unit,
    ): ControlResult {
        guardChange(txn, txnCheck)?.let { return it }
        val fault = faults.take(method)
        if (fault != null && fault !is FakeFault.AppliedButReadBackDiffers) return fault.toControlResult()
        if (sim != null && sim !in sims) {
            return ControlResult.Refused(RefuseReason.NOT_AVAILABLE, "no SIM slot ${sim.index} on this device")
        }
        return synchronized(lock) {
            apply()
            if (fault != null) ControlResult.Failed(READ_BACK_MISMATCH_TEXT) else ControlResult.Done(readBack = null)
        }
    }

    /** True when an injected fault applies to a read that has a "cannot tell" value. */
    private suspend fun readFault(method: String): Boolean {
        val fault = faults.take(method) ?: return false
        if (fault == FakeFault.Hang) awaitCancellation()
        return true
    }

    private suspend fun throwFault(method: String) {
        val fault = faults.take(method) ?: return
        if (fault == FakeFault.Hang) awaitCancellation()
        throw FakeFaultException(fault, method)
    }

    private fun requireSim(sim: SimSlot) {
        require(!sim.isDevice) { "A per-SIM call needs one SIM slot, not the device-wide slot" }
    }

    public companion object {
        /** The methods that change state. */
        public val CHANGE_METHODS: Set<String> = setOf(
            "setAllowedNetTypes", "setNullCipherAllowed", "setTransparency", "setN1Mode",
            "setBandPreference", "setAirplaneMode", "requestReselection", "avoidCell",
            "clearAvoidCell", "restartModem",
        )

        /** The method names that accept faults: the change methods and the reads. */
        public val METHODS: Set<String> = CHANGE_METHODS + setOf(
            "allowedNetTypes",
            "nullCipherAllowed",
            "transparency",
            "n1Mode",
            "bandPreference",
            "radioPower",
        )

        /**
         * Every network type that a SIM can use: the value of [allowedNetTypes] when no layer sets a
         * limit. It excludes the unknown type and "no service".
         */
        public val ALL_NET_TYPES: Set<NetType> =
            NetType.entries.filter { it != NetType.NET_TYPE_UNSPECIFIED && it != NetType.NET_TYPE_NONE }.toSet()
    }
}
