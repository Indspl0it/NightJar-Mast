package dev.nightjar.mast.enforcement.mechanisms.nettype

import dev.nightjar.mast.core.api.action.ActionPlugin
import dev.nightjar.mast.core.api.action.ActualState
import dev.nightjar.mast.core.api.action.ApplyResult
import dev.nightjar.mast.core.api.action.ChangeKind
import dev.nightjar.mast.core.api.action.DesiredState
import dev.nightjar.mast.core.api.action.Plan
import dev.nightjar.mast.core.api.action.PlanOutcome
import dev.nightjar.mast.core.api.action.PreflightResult
import dev.nightjar.mast.core.api.action.RevertResult
import dev.nightjar.mast.core.api.action.Target
import dev.nightjar.mast.core.api.action.VerifyResult
import dev.nightjar.mast.core.api.model.entity.JournalRecord
import dev.nightjar.mast.dal.api.plugin.PluginMeta
import dev.nightjar.mast.dal.api.plugin.SimSlot
import dev.nightjar.mast.dal.api.plugin.TxnId
import dev.nightjar.mast.enforcement.runtime.EnforcementRequest
import dev.nightjar.mast.enforcement.runtime.FakeLog
import dev.nightjar.mast.enforcement.runtime.Rig
import kotlin.time.Duration.Companion.seconds

/** How the fake phone answers a mask write. */
internal enum class WriteMode {
    /** The phone takes the mask. */
    APPLY,

    /** The phone refuses before it changes anything. */
    REFUSE,

    /** The phone takes the mask, but the answer is lost. */
    UNCERTAIN_APPLIED,

    /** The answer is lost and the phone did not change. */
    UNCERTAIN_LOST,

    /** The port throws. */
    THROW,
}

/** A fake phone with one user-reason mask per SIM slot. */
internal class FakeMaskPort(vararg initial: Pair<Int, Long>) : AllowedNetworkTypesPort {
    val masks: HashMap<Int, Long> = HashMap(initial.toMap())
    val writes: MutableList<Pair<Int, Long>> = mutableListOf()
    var readFails: Boolean = false
    var writeMode: WriteMode = WriteMode.APPLY

    /** Bits that the phone keeps allowed whatever is written, for a read-back mismatch. */
    var stickyBits: Long = 0L

    /** Runs inside each write, before the phone changes. */
    var onWrite: (suspend (Int, Long) -> Unit)? = null

    /** The number of next reads that fail, whatever the slot. */
    var failNextReads: Int = 0

    /** When set, each read gives this reason, for example a phone process that restarts. */
    var unavailableReason: String? = null

    override suspend fun readUserMask(slot: Int): MaskReading {
        unavailableReason?.let { return MaskReading.Unavailable(it) }
        if (readFails) return MaskReading.Unavailable("test read failure")
        if (failNextReads > 0) {
            failNextReads -= 1
            return MaskReading.Unavailable("test read failure")
        }
        val mask = masks[slot] ?: return MaskReading.Unavailable("no such slot")
        return MaskReading.Mask(mask)
    }

    override suspend fun writeUserMask(slot: Int, mask: Long): MaskWriting {
        writes += slot to mask
        onWrite?.invoke(slot, mask)
        return when (writeMode) {
            WriteMode.APPLY -> {
                masks[slot] = mask or stickyBits
                MaskWriting.Done
            }
            WriteMode.REFUSE -> MaskWriting.NotWritten("test refusal")
            WriteMode.UNCERTAIN_APPLIED -> {
                masks[slot] = mask or stickyBits
                MaskWriting.Uncertain("test lost answer")
            }
            WriteMode.UNCERTAIN_LOST -> MaskWriting.Uncertain("test lost answer")
            WriteMode.THROW -> error("port broken")
        }
    }
}

/** A voice check that records each asked slot and answers [answer] (ready by default). */
internal class FakeVoiceCheck(var answer: PreflightResult = PreflightResult.Ready) : VoiceCheck {
    val asked: MutableList<Int> = mutableListOf()

    /** The slots for which a change left 2G allowed. */
    val allowed: MutableList<Int> = mutableListOf()

    override suspend fun check(slot: Int): PreflightResult {
        asked += slot
        return answer
    }

    override suspend fun twoGAllowed(slot: Int) {
        allowed += slot
    }
}

/** A store in memory. */
internal class MemoryStore(var state: NetworkTypeState = NetworkTypeState()) : NetworkTypeStore {
    var invalid: Boolean = false
    var failSaves: Boolean = false
    val saves: MutableList<NetworkTypeState> = mutableListOf()

    override suspend fun load(): StoreReading =
        if (invalid) StoreReading.Invalid("test invalid store") else StoreReading.Loaded(state)

    override suspend fun save(state: NetworkTypeState): Boolean {
        if (failSaves) return false
        this.state = state
        saves += state
        return true
    }
}

/** An action whose mechanism is a contribution to the controller, as the action plug-ins use it. */
internal class MaskAction(
    val mechanism: NetworkTypeMechanism,
    override val signallingCost: Boolean = false,
) : ActionPlugin {
    override val meta: PluginMeta = PluginMeta(mechanism.feature.featureId + "_action", 1, 1..1, emptySet(), emptySet())
    override val featureId: String = mechanism.feature.featureId

    override suspend fun changeKind(desired: DesiredState): ChangeKind = mechanism.changeKind()

    override suspend fun observe(target: Target): ActualState = mechanism.observe(target)

    override suspend fun plan(desired: DesiredState, actual: ActualState): PlanOutcome = mechanism.plan(desired, actual)

    override suspend fun preflight(plan: Plan): PreflightResult = mechanism.preflight(plan)

    override suspend fun apply(plan: Plan, txn: TxnId): ApplyResult = mechanism.apply(plan, txn)

    override suspend fun verify(plan: Plan): VerifyResult = mechanism.verify(plan)

    override suspend fun revert(record: JournalRecord): RevertResult = mechanism.revert(record)

    fun target(slot: Int = 0): Target = Target(featureId, SimSlot(slot))

    /** A request that blocks [bits] on [slot]. */
    fun block(bits: Long, slot: Int = 0, trigger: String = "level:guard"): EnforcementRequest =
        EnforcementRequest(this, DesiredState(target(slot), mechanism.desiredValue(bits), "test"), trigger)
}

/** The controller, its fakes and a runtime, wired together. */
internal class NetRig(
    val port: FakeMaskPort = FakeMaskPort(0 to Masks.BASELINE, 1 to Masks.BASELINE),
    val store: MemoryStore = MemoryStore(),
    val voice: FakeVoiceCheck = FakeVoiceCheck(),
) {
    val log: FakeLog = FakeLog()
    val rig: Rig = Rig()
    val controller: NetworkTypeController = newController()

    /** A new controller over the same store and phone, as after a process restart. */
    fun newController(): NetworkTypeController =
        NetworkTypeController(port, store, log, 4.seconds, 5.seconds) { voice }

    fun action(
        featureId: String,
        allowed: Long,
        signallingCost: Boolean = false,
        controller: NetworkTypeController = this.controller,
    ): MaskAction = MaskAction(NetworkTypeMechanism(controller, NetworkTypeFeature(featureId, allowed)), signallingCost)

    /** The newest journal record of [action]. The fake journal lists its records newest first. */
    fun recordOf(action: MaskAction): JournalRecord =
        rig.journal.persisted.first { it.featureId == action.featureId }

    fun mask(slot: Int = 0): Long = port.masks.getValue(slot)
}

/** Synthetic values for the tests. */
internal object Masks {
    const val BASELINE: Long = NetworkTypeBits.REFERENCE_BASELINE
    const val NO_2G: Long = BASELINE and NetworkTypeBits.TWO_G.inv()
    const val NO_3G: Long = BASELINE and NetworkTypeBits.THREE_G.inv()
    const val NO_2G_NO_3G: Long = BASELINE and (NetworkTypeBits.TWO_G or NetworkTypeBits.THREE_G).inv()
    val OFF: String = NetworkTypeBits.toHex(0L)
}
