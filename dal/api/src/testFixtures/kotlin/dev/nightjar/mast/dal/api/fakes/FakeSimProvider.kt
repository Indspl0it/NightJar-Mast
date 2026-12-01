package dev.nightjar.mast.dal.api.fakes

import dev.nightjar.mast.dal.api.model.EfReadResult
import dev.nightjar.mast.dal.api.model.ElementaryFile
import dev.nightjar.mast.dal.api.model.EsimProfile
import dev.nightjar.mast.dal.api.model.Plmn
import dev.nightjar.mast.dal.api.model.SimInfo
import dev.nightjar.mast.dal.api.plugin.PluginMeta
import dev.nightjar.mast.dal.api.plugin.SimSlot
import dev.nightjar.mast.dal.api.provider.SimProvider
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import nightjar.contract.v1.CarrierPrivilegeObserved
import nightjar.contract.v1.SuciProvisioning

/**
 * An in-memory, read-only [SimProvider].
 *
 * A per-SIM read for a slot that is not in [slots] with `present = true` returns the "no SIM" value:
 * [EfReadResult.Error], null or an empty list. A per-SIM call with [SimSlot.DEVICE] is a
 * programming error and throws [IllegalArgumentException].
 *
 * Injected faults map as follows. [readEf] returns [EfReadResult.Unsupported] for
 * [FakeFault.Unsupported] and [EfReadResult.Error] for the others. [homePlmn] and
 * [suciProvisioning] return null. [esimProfiles] and [carrierPrivilegedPackages] throw
 * [FakeFaultException]. [FakeFault.Hang] suspends until the caller cancels.
 *
 * Use synthetic values only, for example the test network `001-01`.
 */
public class FakeSimProvider(
    slots: List<SimInfo> = emptyList(),
    override val meta: PluginMeta = fakeMeta("fake_sim"),
) : SimProvider {
    private val lock = Any()
    private val mutableSlots = MutableStateFlow(slots.toList())
    private val files = mutableMapOf<Pair<SimSlot, ElementaryFile>, EfReadResult>()
    private val homePlmns = mutableMapOf<SimSlot, Plmn>()
    private val suci = mutableMapOf<SimSlot, SuciProvisioning>()
    private val privileged = mutableMapOf<SimSlot, List<CarrierPrivilegeObserved>>()
    private var profiles: List<EsimProfile> = emptyList()

    /** The calls on this fake. */
    public val callLog: FakeCallLog = FakeCallLog()

    /** The injected faults, keyed by method name. */
    public val faults: FakeFaults = FakeFaults(METHODS)

    init {
        checkSlots(slots)
    }

    override val slots: StateFlow<List<SimInfo>> = mutableSlots.asStateFlow()

    /** Replaces the slot list, for example to simulate a SIM change. Each slot occurs once. */
    public fun setSlots(slots: List<SimInfo>) {
        checkSlots(slots)
        mutableSlots.value = slots.toList()
    }

    /** Sets the result of a read of [ef] on [sim]. A [EfReadResult.Present] value is copied. */
    public fun setEf(sim: SimSlot, ef: ElementaryFile, result: EfReadResult) {
        requireSim(sim)
        synchronized(lock) { files[sim to ef] = result.copied() }
    }

    /** Sets the home network of [sim], or removes it when [plmn] is null. */
    public fun setHomePlmn(sim: SimSlot, plmn: Plmn?) {
        requireSim(sim)
        synchronized(lock) { if (plmn == null) homePlmns.remove(sim) else homePlmns[sim] = plmn }
    }

    /** Sets the identity concealment data of [sim], or removes it when [value] is null. */
    public fun setSuciProvisioning(sim: SimSlot, value: SuciProvisioning?) {
        requireSim(sim)
        synchronized(lock) { if (value == null) suci.remove(sim) else suci[sim] = value }
    }

    /** Sets the eSIM profiles. */
    public fun setEsimProfiles(value: List<EsimProfile>) {
        synchronized(lock) { profiles = value.toList() }
    }

    /** Sets the apps with carrier privileges for [sim]. */
    public fun setCarrierPrivilegedPackages(sim: SimSlot, value: List<CarrierPrivilegeObserved>) {
        requireSim(sim)
        synchronized(lock) { privileged[sim] = value.toList() }
    }

    override suspend fun readEf(sim: SimSlot, ef: ElementaryFile): EfReadResult {
        callLog.record("readEf", sim, ef)
        requireSim(sim)
        faults.take("readEf")?.let { fault ->
            return when (fault) {
                FakeFault.Hang -> awaitCancellation()
                FakeFault.Unsupported -> EfReadResult.Unsupported
                else -> EfReadResult.Error(fault.describe())
            }
        }
        if (!isPresent(sim)) return EfReadResult.Error("no SIM in slot ${sim.index}")
        return synchronized(lock) { files[sim to ef]?.copied() } ?: EfReadResult.NotFound
    }

    override suspend fun homePlmn(sim: SimSlot): Plmn? {
        callLog.record("homePlmn", sim)
        requireSim(sim)
        if (readFault("homePlmn")) return null
        if (!isPresent(sim)) return null
        return synchronized(lock) { homePlmns[sim] }
    }

    override suspend fun suciProvisioning(sim: SimSlot): SuciProvisioning? {
        callLog.record("suciProvisioning", sim)
        requireSim(sim)
        if (readFault("suciProvisioning")) return null
        if (!isPresent(sim)) return null
        return synchronized(lock) { suci[sim] }
    }

    override suspend fun esimProfiles(): List<EsimProfile> {
        callLog.record("esimProfiles")
        throwFault("esimProfiles")
        return synchronized(lock) { profiles }
    }

    override suspend fun carrierPrivilegedPackages(sim: SimSlot): List<CarrierPrivilegeObserved> {
        callLog.record("carrierPrivilegedPackages", sim)
        requireSim(sim)
        throwFault("carrierPrivilegedPackages")
        if (!isPresent(sim)) return emptyList()
        return synchronized(lock) { privileged[sim].orEmpty() }
    }

    private fun isPresent(sim: SimSlot): Boolean = mutableSlots.value.any { it.slot == sim && it.present }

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

    private fun checkSlots(slots: List<SimInfo>) {
        require(slots.none { it.slot.isDevice }) { "A SIM slot cannot be the device-wide slot" }
        val duplicates = slots.groupBy { it.slot }.filterValues { it.size > 1 }.keys
        require(duplicates.isEmpty()) { "Each slot occurs once: ${duplicates.map { it.index }}" }
    }

    private fun EfReadResult.copied(): EfReadResult =
        if (this is EfReadResult.Present) EfReadResult.Present(bytes.copyOf()) else this

    public companion object {
        /** The method names that accept faults. */
        public val METHODS: Set<String> = setOf(
            "readEf",
            "homePlmn",
            "suciProvisioning",
            "esimProfiles",
            "carrierPrivilegedPackages",
        )
    }
}
