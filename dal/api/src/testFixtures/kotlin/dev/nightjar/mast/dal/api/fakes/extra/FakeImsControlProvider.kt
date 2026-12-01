package dev.nightjar.mast.dal.api.fakes.extra

import dev.nightjar.mast.dal.api.fakes.DEFAULT_TXN_CHECK
import dev.nightjar.mast.dal.api.fakes.FakeCallLog
import dev.nightjar.mast.dal.api.fakes.FakeFault
import dev.nightjar.mast.dal.api.fakes.FakeFaults
import dev.nightjar.mast.dal.api.fakes.READ_BACK_MISMATCH_TEXT
import dev.nightjar.mast.dal.api.fakes.fakeMeta
import dev.nightjar.mast.dal.api.fakes.guardChange
import dev.nightjar.mast.dal.api.fakes.toControlResult
import dev.nightjar.mast.dal.api.plugin.ControlResult
import dev.nightjar.mast.dal.api.plugin.PluginMeta
import dev.nightjar.mast.dal.api.plugin.RefuseReason
import dev.nightjar.mast.dal.api.plugin.SimSlot
import dev.nightjar.mast.dal.api.plugin.TxnId
import dev.nightjar.mast.dal.api.provider.extra.ImsControlProvider
import dev.nightjar.mast.dal.api.provider.extra.VowifiMode
import kotlinx.coroutines.awaitCancellation
import nightjar.contract.v1.ImsStatus

/**
 * The IMS state of one SIM slot in [FakeImsControlProvider].
 *
 * @property registered True when IMS is registered.
 * @property tech The access technology of the IMS registration.
 * @property wifiTrusted True when the current Wi-Fi network is familiar.
 * @property volte True when voice over LTE is on.
 * @property vowifi The Wi-Fi calling mode.
 */
public data class FakeImsState(
    public val registered: Boolean = true,
    public val tech: ImsStatus.Tech = ImsStatus.Tech.TECH_LTE,
    public val wifiTrusted: Boolean = false,
    public val volte: Boolean = true,
    public val vowifi: VowifiMode = VowifiMode.ON,
)

/**
 * An in-memory [ImsControlProvider].
 *
 * [state] returns the stored state. A slot that is not in [sims], or an injected fault, gives an
 * empty status (not registered, technology `TECH_UNSPECIFIED`): the "cannot tell" value.
 * [FakeFault.Hang] suspends until the caller cancels.
 *
 * Every change runs these checks in order. A refused or failed change leaves the state unchanged.
 * 1. The journal transaction is valid ([txnCheck]), else [RefuseReason.NO_TXN].
 * 2. The emergency state is not checked.
 *    A restoring change, which sets the value back to the initial value of the slot, is allowed
 *    in every emergency state.
 * 3. An injected fault, if any, gives its result. [FakeFault.AppliedButReadBackDiffers] applies
 *    the change and returns [ControlResult.Failed] with [READ_BACK_MISMATCH_TEXT].
 * 4. The slot is in [sims], else [RefuseReason.NOT_AVAILABLE].
 *
 * A change has no read-back value. A device-wide slot is a programming error and throws
 * [IllegalArgumentException].
 *
 * @param initial The initial state per slot. A slot in [sims] without an entry starts with
 *   [FakeImsState] defaults.
 */
public class FakeImsControlProvider(
    initial: Map<SimSlot, FakeImsState> = emptyMap(),
    public val sims: Set<SimSlot> = setOf(SimSlot(0), SimSlot(1)),
    override val meta: PluginMeta = fakeMeta("fake_ims_control"),
) : ImsControlProvider {
    private val lock = Any()
    private val original: Map<SimSlot, FakeImsState>
    private val current: MutableMap<SimSlot, FakeImsState>

    init {
        require(sims.none { it.isDevice }) { "The SIM slots of the fake cannot contain the device-wide slot" }
        require(initial.keys.all { it in sims }) { "The initial state names a SIM slot that is not in sims" }
        original = sims.associateWith { initial[it] ?: FakeImsState() }
        current = original.toMutableMap()
    }

    /** The calls on this fake. */
    public val callLog: FakeCallLog = FakeCallLog()

    /** The injected faults, keyed by method name. */
    public val faults: FakeFaults = FakeFaults(METHODS)

    /** The journal check. A transaction that fails it is refused with [RefuseReason.NO_TXN]. */
    @Volatile public var txnCheck: (TxnId) -> Boolean = DEFAULT_TXN_CHECK

    /** The stored state of [sim], without a recorded call, or null for a slot not in [sims]. */
    public fun stateOf(sim: SimSlot): FakeImsState? = synchronized(lock) { current[sim] }

    /** Changes the stored state of [sim] outside the change path, for example a new Wi-Fi network. */
    public fun setState(sim: SimSlot, state: FakeImsState) {
        require(sim in sims) { "No SIM slot ${sim.index} on this fake" }
        synchronized(lock) { current[sim] = state }
    }

    override suspend fun state(sim: SimSlot): ImsStatus {
        callLog.record("state", sim)
        requireSim(sim)
        faults.take("state")?.let { fault ->
            if (fault == FakeFault.Hang) awaitCancellation()
            return UNKNOWN_STATUS
        }
        val s = stateOf(sim) ?: return UNKNOWN_STATUS
        return ImsStatus(
            registered = s.registered,
            tech = s.tech,
            wifi_trusted = s.wifiTrusted,
            volte_enabled = s.volte,
            vowifi_enabled = s.vowifi == VowifiMode.ON || (s.vowifi == VowifiMode.TRUSTED_ONLY && s.wifiTrusted),
        )
    }

    override suspend fun setVolte(sim: SimSlot, enabled: Boolean, txn: TxnId): ControlResult {
        callLog.record("setVolte", sim, enabled, txn)
        requireSim(sim)
        return change("setVolte", sim, txn) {
            it.copy(volte = enabled)
        }
    }

    override suspend fun setVowifi(sim: SimSlot, mode: VowifiMode, txn: TxnId): ControlResult {
        callLog.record("setVowifi", sim, mode, txn)
        requireSim(sim)
        return change("setVowifi", sim, txn) {
            it.copy(vowifi = mode)
        }
    }

    private suspend fun change(
        method: String,
        sim: SimSlot,
        txn: TxnId,
        update: (FakeImsState) -> FakeImsState,
    ): ControlResult {
        guardChange(txn, txnCheck)?.let { return it }
        val fault = faults.take(method)
        if (fault != null && fault !is FakeFault.AppliedButReadBackDiffers) return fault.toControlResult()
        return synchronized(lock) {
            val before = current[sim]
            if (before == null) {
                ControlResult.Refused(RefuseReason.NOT_AVAILABLE, "no SIM slot ${sim.index} on this device")
            } else {
                current[sim] = update(before)
                if (fault !=
                    null
                ) {
                    ControlResult.Failed(READ_BACK_MISMATCH_TEXT)
                } else {
                    ControlResult.Done(readBack = null)
                }
            }
        }
    }

    private fun requireSim(sim: SimSlot) {
        require(!sim.isDevice) { "An IMS call needs one SIM slot, not the device-wide slot" }
    }

    public companion object {
        /** The method names that accept faults. */
        public val METHODS: Set<String> = setOf("state", "setVolte", "setVowifi")

        /** The status for "cannot tell": not registered, unknown technology. */
        public val UNKNOWN_STATUS: ImsStatus = ImsStatus(registered = false, tech = ImsStatus.Tech.TECH_UNSPECIFIED)
    }
}
