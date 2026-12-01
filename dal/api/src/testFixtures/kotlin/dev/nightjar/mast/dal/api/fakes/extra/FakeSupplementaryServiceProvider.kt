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
import dev.nightjar.mast.dal.api.provider.extra.SsPath
import dev.nightjar.mast.dal.api.provider.extra.SsService
import dev.nightjar.mast.dal.api.provider.extra.SupplementaryServiceProvider
import kotlinx.coroutines.awaitCancellation
import nightjar.contract.v1.ForwardingState

/**
 * The state of one supplementary service in [FakeSupplementaryServiceProvider].
 *
 * @property active True when the service is on.
 * @property targetMasked The masked forwarding target for display, or empty. Never a real number.
 */
public data class FakeSsEntry(public val active: Boolean, public val targetMasked: String = "")

/**
 * An in-memory [SupplementaryServiceProvider].
 *
 * [query]:
 * - A slot that is not in [sims], or an injected fault, gives `RESULT_ERROR` (the "cannot tell"
 *   value). [FakeFault.Hang] suspends until the caller cancels.
 * - A path that the slot does not support ([paths]) gives `RESULT_UNSUPPORTED`.
 * - Otherwise `RESULT_OK` with the stored state. A service without a stored entry is off.
 *
 * [deactivate] runs these checks in order. A refused or failed call leaves the state unchanged.
 * 1. The journal transaction is valid ([txnCheck]), else [RefuseReason.NO_TXN].
 * 2. The emergency state is not checked.
 *    A deactivation causes signalling, so it is never a restoring change.
 * 3. An injected fault, if any, gives its result. [FakeFault.AppliedButReadBackDiffers] applies
 *    the change and returns [ControlResult.Failed] with [READ_BACK_MISMATCH_TEXT].
 * 4. The slot is in [sims], else [RefuseReason.NOT_AVAILABLE].
 *
 * A device-wide slot is a programming error and throws [IllegalArgumentException].
 *
 * @param initial The initial state per slot and service.
 * @param sims The SIM slots of the fake device.
 * @param paths The paths that each slot supports. A slot without an entry supports both paths.
 */
public class FakeSupplementaryServiceProvider(
    initial: Map<SimSlot, Map<SsService, FakeSsEntry>> = emptyMap(),
    public val sims: Set<SimSlot> = setOf(SimSlot(0), SimSlot(1)),
    paths: Map<SimSlot, Set<SsPath>> = emptyMap(),
    override val meta: PluginMeta = fakeMeta("fake_supplementary_services"),
) : SupplementaryServiceProvider {
    private val lock = Any()
    private val state: MutableMap<SimSlot, MutableMap<SsService, FakeSsEntry>> = mutableMapOf()
    private val supportedPaths: Map<SimSlot, Set<SsPath>> = paths.mapValues { it.value.toSet() }

    init {
        require(sims.none { it.isDevice }) { "The SIM slots of the fake cannot contain the device-wide slot" }
        require(initial.keys.all { it in sims }) { "The initial state names a SIM slot that is not in sims" }
        require(supportedPaths.keys.all { it in sims }) { "The paths name a SIM slot that is not in sims" }
        initial.forEach { (sim, services) -> state[sim] = services.toMutableMap() }
    }

    /** The calls on this fake. */
    public val callLog: FakeCallLog = FakeCallLog()

    /** The injected faults, keyed by method name. */
    public val faults: FakeFaults = FakeFaults(METHODS)

    /** The journal check. A transaction that fails it is refused with [RefuseReason.NO_TXN]. */
    @Volatile public var txnCheck: (TxnId) -> Boolean = DEFAULT_TXN_CHECK

    /** The stored state of [service] on [sim], without a recorded call. Off when nothing is stored. */
    public fun entry(sim: SimSlot, service: SsService): FakeSsEntry =
        synchronized(lock) { state[sim]?.get(service) } ?: FakeSsEntry(active = false)

    /** Sets [service] on [sim], for example to model a forwarding that someone else set. No call is recorded. */
    public fun set(sim: SimSlot, service: SsService, entry: FakeSsEntry) {
        require(sim in sims) { "No SIM slot ${sim.index} on this fake" }
        synchronized(lock) { state.getOrPut(sim) { mutableMapOf() }[service] = entry }
    }

    override suspend fun query(sim: SimSlot, service: SsService, path: SsPath): ForwardingState {
        callLog.record("query", sim, service, path)
        requireSim(sim)
        faults.take("query")?.let { fault ->
            if (fault == FakeFault.Hang) awaitCancellation()
            return result(service, path, ForwardingState.Result.RESULT_ERROR)
        }
        if (sim !in sims) return result(service, path, ForwardingState.Result.RESULT_ERROR)
        if (path !in (supportedPaths[sim] ?: SsPath.entries.toSet())) {
            return result(service, path, ForwardingState.Result.RESULT_UNSUPPORTED)
        }
        val current = entry(sim, service)
        return ForwardingState(
            service = service.toProto(),
            active = current.active,
            target_masked = if (current.active) current.targetMasked else "",
            path = path.toProto(),
            result = ForwardingState.Result.RESULT_OK,
        )
    }

    override suspend fun deactivate(sim: SimSlot, service: SsService, txn: TxnId): ControlResult {
        callLog.record("deactivate", sim, service, txn)
        requireSim(sim)
        guardChange(txn, txnCheck)?.let { return it }
        val fault = faults.take("deactivate")
        if (fault != null && fault !is FakeFault.AppliedButReadBackDiffers) return fault.toControlResult()
        if (sim !in
            sims
        ) {
            return ControlResult.Refused(RefuseReason.NOT_AVAILABLE, "no SIM slot ${sim.index} on this device")
        }
        return synchronized(lock) {
            state.getOrPut(sim) { mutableMapOf() }[service] = FakeSsEntry(active = false)
            if (fault != null) ControlResult.Failed(READ_BACK_MISMATCH_TEXT) else ControlResult.Done(readBack = null)
        }
    }

    private fun result(service: SsService, path: SsPath, result: ForwardingState.Result) = ForwardingState(
        service = service.toProto(),
        active = false,
        path = path.toProto(),
        result = result,
    )

    private fun requireSim(sim: SimSlot) {
        require(!sim.isDevice) { "A supplementary service call needs one SIM slot, not the device-wide slot" }
    }

    public companion object {
        /** The method names that accept faults. */
        public val METHODS: Set<String> = setOf("query", "deactivate")
    }
}

/** The contract enum value of this service. */
public fun SsService.toProto(): ForwardingState.Service = when (this) {
    SsService.CFU -> ForwardingState.Service.SERVICE_CFU
    SsService.CFB -> ForwardingState.Service.SERVICE_CFB
    SsService.CFNRY -> ForwardingState.Service.SERVICE_CFNRY
    SsService.CFNRC -> ForwardingState.Service.SERVICE_CFNRC
    SsService.CW -> ForwardingState.Service.SERVICE_CW
    SsService.CLIR -> ForwardingState.Service.SERVICE_CLIR
    SsService.BAOC -> ForwardingState.Service.SERVICE_BAOC
    SsService.BOIC -> ForwardingState.Service.SERVICE_BOIC
    SsService.BAIC -> ForwardingState.Service.SERVICE_BAIC
    SsService.BICROAM -> ForwardingState.Service.SERVICE_BICROAM
}

/** The contract enum value of this path. */
public fun SsPath.toProto(): ForwardingState.Path = when (this) {
    SsPath.CS_MMI -> ForwardingState.Path.PATH_CS_MMI
    SsPath.IMS_UT -> ForwardingState.Path.PATH_IMS_UT
}
