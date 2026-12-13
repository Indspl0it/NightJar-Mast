package dev.nightjar.mast.enforcement.mechanisms.nettype

import dagger.BindsOptionalOf
import dagger.Module
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import dev.nightjar.mast.core.api.action.ActualState
import dev.nightjar.mast.core.api.action.ApplyResult
import dev.nightjar.mast.core.api.action.Plan
import dev.nightjar.mast.core.api.action.PreflightResult
import dev.nightjar.mast.core.api.action.RevertResult
import dev.nightjar.mast.core.api.action.Target
import dev.nightjar.mast.core.api.action.VerifyResult
import dev.nightjar.mast.core.api.model.entity.JournalRecord
import dev.nightjar.mast.dal.api.plugin.RefuseReason
import dev.nightjar.mast.dal.api.plugin.TxnId
import dev.nightjar.mast.enforcement.mechanisms.PhoneReadiness
import dev.nightjar.mast.enforcement.runtime.AndroidEnforcementLog
import dev.nightjar.mast.enforcement.runtime.EnforcementLog
import dev.nightjar.mast.enforcement.runtime.revertPrecheck
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.util.Optional
import javax.inject.Inject
import javax.inject.Provider
import javax.inject.Singleton
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/**
 * One feature that adds blocked bits to the network-type controller.
 *
 * @property featureId the feature, for example `block_2g`. It is also the key of the contribution.
 * @property allowedBits the only bits that this feature may block, for example
 *   [NetworkTypeBits.TWO_G]. A value with any other bit is refused.
 */
data class NetworkTypeFeature(val featureId: String, val allowedBits: Long) {
    init {
        require(NetworkTypeState.isFeatureId(featureId)) { "Not a valid feature ID: $featureId" }
        require(allowedBits > 0L) { "A feature must be allowed to block at least one type." }
        require(allowedBits and NetworkTypeBits.ALL_KNOWN.inv() == 0L) { "A feature can block known types only." }
    }
}

/**
 * The voice check before a mask that blocks more 2G on a SIM. Without 2G a call needs IMS voice
 * (VoLTE), so every feature that blocks 2G through the controller (block 2G on the fallback path,
 * cell avoid, the network hint policy) asks it first. A refusal keeps 2G on and names the reason.
 */
fun interface VoiceCheck {
    /** [PreflightResult.Ready] when calls keep working without 2G on [slot], else a refusal. Never throws, except for cancellation. */
    suspend fun check(slot: Int): PreflightResult

    /**
     * Called after a change of the mask left 2G allowed on [slot], outside every lock. The voice
     * guard puts back the VoLTE value that it changed for a 2G block that is over. Never throws,
     * except for cancellation.
     */
    suspend fun twoGAllowed(slot: Int) {}

    companion object {
        /** No check: every mask may go on. */
        val NONE: VoiceCheck = VoiceCheck { PreflightResult.Ready }
    }
}

/** Declares the optional [VoiceCheck] of the controller. The app binds it to the voice guard. */
@Module
@InstallIn(SingletonComponent::class)
abstract class NetworkTypeVoiceModule {
    @BindsOptionalOf
    abstract fun voiceCheck(): VoiceCheck
}

/**
 * The network-type controller. It is the only writer of the user-reason allowed network types
 * mask. Several features (block 2G on the fallback path, block 3G, network hints, a short
 * re-registration) block bits of the same mask. Each feature only adds its contribution here, and
 * the controller writes one composite mask for the slot:
 *
 * `mask = baseline & ~union(blocked bits)`
 *
 * The baseline is the mask that the controller observed before its first change on the slot. It
 * is kept on disk ([NetworkTypeStore]) until the last contribution of the slot is removed and the
 * read-back shows the baseline again. Removing one contribution recomputes the mask from the
 * baseline, so the bits of the other features stay blocked.
 *
 * The value of a feature, as the journal records it, is the set of its bits that are blocked now,
 * as 16 hex digits ([NetworkTypeBits.toHex]): its whole stored contribution while the phone blocks
 * all of it, otherwise only the part that the phone blocks. The value is always read from the
 * phone, so a reboot or a carrier reset that allows the bits again shows as a different value, and
 * the reconciler applies the block again. The bits of the
 * other features in a new composite are only the bits that are blocked now, so a stale entry can
 * never block a bit again by itself.
 *
 * Safety rules:
 * - All calls run through the enforcement runtime: [observe], [preflight], [apply], [verify] and
 *   [revert] are the steps of a journal transaction. The runtime takes the signalling cap, checks
 *   the expected-previous value and reverts on a read-back mismatch.
 * - A composite mask that allows no type, that is GSM only, or that removes LTE and NR while the
 *   baseline has one of them, is never written.
 * - The stored state is written before the phone and again after it, so a crash at any point
 *   leaves a state that the start-up resolution of the runtime can settle from the phone.
 * - One lock per slot, so two features never compute or write the mask of a slot at the same time,
 *   and a phone call that hangs on one SIM never holds back the other SIM. A separate store lock
 *   covers only the store file: each save merges the state of one slot into the newest stored
 *   state. The order is always slot lock, then store lock. No phone call runs under the store lock.
 * - A mask that blocks more 2G on a SIM asks the [VoiceCheck] first, outside every lock.
 */
@Singleton
class NetworkTypeController internal constructor(
    private val port: AllowedNetworkTypesPort,
    private val store: NetworkTypeStore,
    private val log: EnforcementLog,
    private val readTimeout: Duration,
    private val writeTimeout: Duration,
    private val voice: () -> VoiceCheck = { VoiceCheck.NONE },
) {
    /** The voice check comes through a [Provider]: the voice guard is built at its first use. */
    @Inject
    constructor(
        port: AllowedNetworkTypesPort,
        store: NetworkTypeStore,
        log: AndroidEnforcementLog,
        voice: Optional<Provider<VoiceCheck>>,
    ) : this(port, store, log, READ_TIMEOUT, WRITE_TIMEOUT, { voice.map { it.get() }.orElse(VoiceCheck.NONE) })

    /** One lock per SIM slot. It covers the mask read, the write and the slot's stored state. */
    private val slotLocks: List<Mutex> = List(NetworkTypeState.MAX_SLOT + 1) { Mutex() }

    /** Covers [cached] and every read and write of the store file. Taken after a slot lock, never before. */
    private val storeLock = Mutex()

    /** The last state read from or written to the store. Guarded by [storeLock]. */
    private var cached: NetworkTypeState? = null

    private fun lockOf(slot: Int): Mutex = slotLocks[slot]

    /**
     * Reads the value of [feature] on the slot of [target]: the bits of its contribution that are
     * blocked now. The value is unknown when the slot is not a SIM slot, the store is not valid or
     * the mask cannot be read.
     */
    suspend fun observe(feature: NetworkTypeFeature, target: Target): ActualState {
        if (target.featureId != feature.featureId) return ActualState.unknown(target)
        val slot = slotOf(target) ?: return ActualState.unknown(target)
        return lockOf(slot).withLock {
            val state = loadState() ?: return@withLock ActualState.unknown(target)
            val mask = readMask(slot) ?: return@withLock ActualState.unknown(target)
            val blocked = blockedNow(state.slot(slot), feature, mask) ?: return@withLock ActualState.unknown(target)
            ActualState(target, NetworkTypeBits.toHex(blocked))
        }
    }

    /**
     * True when the user-reason mask of [slot] allows no 2G type, false when it allows one, null
     * when the slot is not a SIM slot or the mask cannot be read. The VoLTE switch-off asks it: a SIM
     * with no 2G and no VoLTE cannot make calls.
     */
    suspend fun twoGBlocked(slot: Int): Boolean? {
        if (slot !in 0..NetworkTypeState.MAX_SLOT) return null
        val mask = lockOf(slot).withLock { readMask(slot) } ?: return null
        return mask and NetworkTypeBits.TWO_G == 0L
    }

    /**
     * The checks before a change: a SIM slot, valid values, a readable state and mask, the
     * expected previous value, a known or capturable baseline and a safe composite mask. A mask that
     * blocks 2G that the phone allows now then asks the [VoiceCheck], after the slot lock is released.
     */
    suspend fun preflight(feature: NetworkTypeFeature, plan: Plan): PreflightResult {
        if (plan.target.featureId != feature.featureId || plan.mechanism != MECHANISM) {
            return PreflightResult.Unsupported
        }
        val slot = slotOf(plan.target) ?: return PreflightResult.Unsupported
        val newBits = contributionOf(feature, plan.newValue)
            ?: return PreflightResult.Refused(RefuseReason.NOT_ALLOW_LISTED, "The new value is not valid bits.")
        val prevBits = if (plan.previousUnknown) {
            null
        } else {
            previousOf(feature, plan)
                ?: return PreflightResult.Refused(RefuseReason.PREV_MISMATCH, "The previous value is not valid.")
        }
        val checked = lockOf(slot).withLock {
            // A stored state or a mask that cannot be read does not stop the change: it applies and
            // the old value is not saved. With neither a mask nor a stored baseline there is nothing
            // to build the new mask from, and the apply reports that.
            // A phone that is not ready (its process restarts, or it has not loaded the SIM's
            // settings) refuses the change before any journal entry; the ready event runs it later.
            val inputs = when (val got = inputsLocked(feature, slot)) {
                is Got.Ok -> got.inputs
                Got.NotReady -> return@withLock Checked(PhoneReadiness.refusal(), blocksTwoG = false)
                Got.Missing -> return@withLock Checked(PreflightResult.Ready, blocksTwoG = false)
            }
            if (prevBits != null && inputs.blocked != null && inputs.blocked != prevBits) {
                return@withLock Checked(PreflightResult.Refused(RefuseReason.PREV_MISMATCH, "The blocked bits changed."), false)
            }
            when (val draft = draft(inputs.slotState, feature.featureId, inputs.mask, newBits)) {
                is Draft.No -> Checked(PreflightResult.Refused(draft.reason, draft.detail), blocksTwoG = false)
                is Draft.Ok -> Checked(PreflightResult.Ready, blocksMoreTwoG(inputs.mask, draft.composite))
            }
        }
        if (checked.result != PreflightResult.Ready || !checked.blocksTwoG) return checked.result
        // The voice check can change VoLTE through its own journal transaction, so it runs with no
        // lock of this controller held.
        return voiceCheck(feature, slot)
    }

    /** The result of the locked part of [preflight], and whether its mask blocks more 2G. */
    private class Checked(val result: PreflightResult, val blocksTwoG: Boolean)

    private suspend fun voiceCheck(feature: NetworkTypeFeature, slot: Int): PreflightResult = try {
        voice().check(slot)
    } catch (e: CancellationException) {
        throw e
    } catch (@Suppress("TooGenericExceptionCaught") e: Exception) {
        log.warn("${feature.featureId}: the voice check failed. 2G stays on.", e)
        PreflightResult.Refused(RefuseReason.NOT_AVAILABLE, "voice_check_error: ${e::class.java.simpleName}")
    }

    /**
     * Applies [plan] in the journal transaction [txn]: stores the contribution, writes the
     * composite mask and reads it back. It runs in a non-cancellable context, and each phone call
     * has its own timeout.
     */
    @Suppress("UNUSED_PARAMETER")
    suspend fun apply(feature: NetworkTypeFeature, plan: Plan, txn: TxnId): ApplyResult = withContext(NonCancellable) {
        if (plan.target.featureId != feature.featureId || plan.mechanism != MECHANISM) {
            return@withContext ApplyResult.Unsupported
        }
        val slot = slotOf(plan.target) ?: return@withContext ApplyResult.Unsupported
        val newBits = contributionOf(feature, plan.newValue)
            ?: return@withContext ApplyResult.Failed("The new value is not a valid set of bits.")
        val prevBits = if (plan.previousUnknown) {
            null
        } else {
            previousOf(feature, plan) ?: return@withContext ApplyResult.Failed("The previous value is not valid.")
        }
        var allowsTwoG = false
        val result = lockOf(slot).withLock {
            val inputs = when (val got = inputsLocked(feature, slot)) {
                is Got.Ok -> got.inputs
                Got.NotReady -> return@withLock PhoneReadiness.applyRefusal()
                Got.Missing -> return@withLock ApplyResult.Failed("The mask cannot be read and no earlier mask is stored.")
            }
            if (prevBits != null && inputs.blocked != null && inputs.blocked != prevBits) {
                return@withLock ApplyResult.Refused(RefuseReason.PREV_MISMATCH, "The blocked bits changed.")
            }
            val unsaved = plan.previousUnknown || inputs.oldValueUnknown
            when (val change = changeLocked(inputs.slotState, slot, feature.featureId, inputs.mask, newBits)) {
                is Change.Written -> {
                    allowsTwoG = change.allowsTwoG()
                    ApplyResult.Applied(readBackText(change, feature), oldValueNotSaved = unsaved)
                }
                is Change.Refused -> ApplyResult.Refused(change.reason, change.detail)
                is Change.NotWritten -> ApplyResult.Failed(change.detail)
                is Change.Uncertain -> ApplyResult.Uncertain(change.detail)
            }
        }
        if (allowsTwoG) twoGAllowed(feature, slot)
        result
    }

    /** Reads the mask back and compares the blocked bits of the feature with the new value of [plan]. */
    suspend fun verify(feature: NetworkTypeFeature, plan: Plan): VerifyResult {
        if (plan.target.featureId != feature.featureId) return VerifyResult.Unknown("The plan is for another feature.")
        val slot = slotOf(plan.target) ?: return VerifyResult.Unknown("The target is not a SIM slot.")
        return lockOf(slot).withLock {
            val state = loadState() ?: return@withLock VerifyResult.Unknown("The stored state is not valid.")
            val mask = readMask(slot) ?: return@withLock VerifyResult.Unknown("The mask cannot be read.")
            val blocked = blockedNow(state.slot(slot), feature, mask)
                ?: return@withLock VerifyResult.Unknown("The stored state is not valid.")
            VerifyResult.of(plan, ActualState(plan.target, NetworkTypeBits.toHex(blocked)))
        }
    }

    /**
     * Puts back the previous contribution of [record] and writes the composite mask again.
     */
    suspend fun revert(feature: NetworkTypeFeature, record: JournalRecord): RevertResult = withContext(NonCancellable) {
        if (record.featureId != feature.featureId || record.mechanism != MECHANISM) {
            return@withContext RevertResult.Unsupported
        }
        val sim = record.sim ?: return@withContext RevertResult.Unsupported
        val target = Target(record.featureId, sim)
        val slot = slotOf(target) ?: return@withContext RevertResult.Unsupported
        val prevBits = if (record.prevAbsent) 0L else contributionOf(feature, record.prevValue)
        if (prevBits == null) return@withContext RevertResult.Failed("The previous value is not a valid set of bits.")
        var allowsTwoG = false
        val result = lockOf(slot).withLock {
            // A stored state or a mask that cannot be read does not stop the revert.
            val inputs = when (val got = inputsLocked(feature, slot)) {
                is Got.Ok -> got.inputs
                Got.NotReady -> return@withLock PhoneReadiness.revertRefusal()
                Got.Missing -> return@withLock RevertResult.Failed("The mask cannot be read and no earlier mask is stored.")
            }
            val current = inputs.blocked?.let { ActualState(target, NetworkTypeBits.toHex(it)) } ?: ActualState.unknown(target)
            revertPrecheck(record, current)?.let { return@withLock it }
            when (val change = changeLocked(inputs.slotState, slot, feature.featureId, inputs.mask, prevBits)) {
                is Change.Written -> {
                    allowsTwoG = change.allowsTwoG()
                    RevertResult.Reverted(readBackText(change, feature))
                }
                is Change.Refused -> RevertResult.Refused(change.reason, change.detail)
                is Change.NotWritten -> RevertResult.Failed(change.detail)
                is Change.Uncertain -> RevertResult.Uncertain(change.detail)
            }
        }
        if (allowsTwoG) twoGAllowed(feature, slot)
        result
    }

    /** Tells the voice check that 2G is allowed on [slot] again. A failure is logged and changes nothing. */
    private suspend fun twoGAllowed(feature: NetworkTypeFeature, slot: Int) {
        try {
            voice().twoGAllowed(slot)
        } catch (e: CancellationException) {
            throw e
        } catch (@Suppress("TooGenericExceptionCaught") e: Exception) {
            log.warn("${feature.featureId}: the voice guard could not put VoLTE back.", e)
        }
    }

    // ---------------------------------------------------------------------------------------------
    // The write

    /**
     * Sets the contribution of [featureId] on [slot] to [newBits] and writes the composite mask.
     * [slotState] is the stored state of the slot and [mask] the mask, both read under the same
     * slot lock. The caller holds the lock of [slot].
     */
    private suspend fun changeLocked(
        slotState: SlotState,
        slot: Int,
        featureId: String,
        mask: Long,
        newBits: Long,
    ): Change {
        val draft = when (val result = draft(slotState, featureId, mask, newBits)) {
            is Draft.No -> return Change.Refused(result.reason, result.detail)
            is Draft.Ok -> result
        }
        // Write-ahead: store the old and the new bits together before the phone changes. A crash
        // after this point leaves bits in the store that the phone may not block. They count only
        // where the phone blocks them, so they never block a bit again by themselves.
        val old = slotState.contributionOf(featureId)
        val aheadSlot = slotState.copy(baseline = draft.baseline).withContribution(featureId, old or newBits)
        if (!saveSlot(slot, aheadSlot)) return Change.NotWritten("The state was not stored. Nothing was written.")

        val readBack = if (draft.composite == mask) {
            mask
        } else {
            when (val written = writeMask(slot, draft.composite)) {
                MaskWriting.Done -> readMask(slot)
                is MaskWriting.NotWritten -> {
                    if (!saveSlot(slot, slotState)) log.warn("$featureId: the state was not restored after a refused write.")
                    return Change.NotWritten("The phone service did not take the mask: ${written.reason}")
                }
                is MaskWriting.Uncertain -> return Change.Uncertain("The mask write did not answer: ${written.detail}")
            }
        }
        var finalSlot = aheadSlot.withContribution(featureId, newBits)
        if (finalSlot.contributions.isEmpty() && readBack == draft.baseline) {
            // The last contribution is gone and the phone shows the baseline again. A later first
            // change observes a new baseline, so a choice of the user in between is kept.
            finalSlot = finalSlot.copy(baseline = null)
        }
        if (!saveSlot(slot, finalSlot)) {
            log.warn("$featureId: the state after the write was not stored. The stored bits stay a superset.")
            return Change.Written(readBack, aheadSlot)
        }
        return Change.Written(readBack, finalSlot)
    }

    /** Computes the composite mask for [newBits] and checks that it is safe to write. */
    private fun draft(slotState: SlotState, featureId: String, mask: Long, newBits: Long): Draft {
        // A slot with no stored baseline takes the mask that the phone shows now as its baseline.
        val stored = slotState.baseline
            ?: if (mask > 0L) mask else return Draft.No(RefuseReason.NOT_AVAILABLE, "The slot has no baseline mask.")
        val baseline = refreshedBaseline(slotState, stored, mask)
        val composite = baseline and (newBits or blockedByOthers(slotState, featureId, mask)).inv()
        val blocksAllowedBits = mask and composite.inv() != 0L
        if (composite == 0L) return Draft.No(RefuseReason.NEVER_TOUCH, "The mask would allow no network type.")
        if (blocksAllowedBits) {
            unsafeReason(composite, baseline)?.let { return Draft.No(RefuseReason.NEVER_TOUCH, it) }
        }
        return Draft.Ok(baseline, composite)
    }

    /**
     * The baseline to build the composite from, refreshed against the mask that the phone shows now.
     *
     * The stored baseline is the mask from before the first NightJar change. The user or the OEM can
     * change the mask after that. A composite built from the old baseline would then write the old
     * choice back over the new one. So every bit that no NightJar contribution covers is read from
     * the phone, and only the bits of the contributions come from the stored baseline (the phone
     * shows them blocked, so it cannot tell what they were). The result is the new mask with the
     * NightJar bits added back. When nothing outside the contributions changed, it equals [stored].
     */
    private fun refreshedBaseline(slotState: SlotState, stored: Long, mask: Long): Long {
        if (slotState.baseline == null) return stored
        var ours = 0L
        for (contribution in slotState.contributions.values) ours = ours or contribution
        val foreign = ours.inv()
        val merged = (mask and foreign) or (stored and ours)
        if (merged == stored) return stored
        log.warn("The allowed network types changed outside NightJar. The new mask is the base now.")
        return merged
    }

    /**
     * The value of [feature] for the phone [mask]:
     * - the whole stored contribution when [mask] blocks every one of its bits that the baseline
     *   allows (bits that the baseline never allowed cannot be blocked any further),
     * - otherwise only the bits that the baseline allows and [mask] blocks. A reboot that allowed
     *   the bits again therefore reads as 0, the value before the change.
     *
     * Returns null when the stored state does not fit the feature: bits that the feature may not
     * block, or a contribution without a baseline.
     */
    private fun blockedNow(slotState: SlotState, feature: NetworkTypeFeature, mask: Long): Long? {
        val bits = slotState.contributionOf(feature.featureId)
        if (bits and feature.allowedBits.inv() != 0L) {
            log.warn("${feature.featureId}: the stored contribution has bits that the feature cannot block.")
            return null
        }
        if (bits == 0L) return 0L
        val baseline = slotState.baseline ?: return null
        val inBaseline = bits and baseline
        return if (inBaseline and mask == 0L) bits else inBaseline and mask.inv()
    }

    /** The value of the feature after a write, from its read-back, or null without a read-back. */
    private fun readBackText(change: Change.Written, feature: NetworkTypeFeature): String? {
        val readBack = change.readBack ?: return null
        return blockedNow(change.slotState, feature, readBack)?.let(NetworkTypeBits::toHex)
    }

    /**
     * True when [composite] blocks a 2G type that the phone [mask] allows now: without that 2G, a
     * call on the SIM needs IMS voice. A mask that only keeps 2G blocked, or blocks only other types,
     * asks nothing.
     */
    private fun blocksMoreTwoG(mask: Long, composite: Long): Boolean =
        mask and NetworkTypeBits.TWO_G and composite.inv() != 0L

    private fun blockedByOthers(slotState: SlotState, featureId: String, mask: Long): Long {
        var bits = 0L
        for ((other, contribution) in slotState.contributions) {
            if (other != featureId) bits = bits or (contribution and mask.inv())
        }
        return bits
    }

    // ---------------------------------------------------------------------------------------------
    // Store and phone calls

    /**
     * What a change or a revert starts from. [mask] is the mask of the phone, or the stored baseline
     * when the phone mask cannot be read. [blocked] is the value of the feature now, or null when it
     * is not known: the stored state is not valid, the mask cannot be read or the state does not fit
     * the feature.
     */
    private class Inputs(val slotState: SlotState, val mask: Long, val blocked: Long?) {
        val oldValueUnknown: Boolean get() = blocked == null
    }

    /** The inputs of a change, or why there are none. */
    private sealed interface Got {
        class Ok(val inputs: Inputs) : Got

        /** The phone is not ready: a stored baseline must not stand in for the SIM's value now. */
        data object NotReady : Got

        /** Neither a readable mask nor a stored baseline. */
        data object Missing : Got
    }

    /**
     * The inputs of a change on [slot]. [Got.NotReady] when the phone is not ready, and
     * [Got.Missing] when there is neither a readable mask nor a stored baseline to build the new
     * mask from. The caller holds the lock of [slot]. A stored state that is not valid counts as
     * empty: the change still applies, and the old value is not saved.
     */
    private suspend fun inputsLocked(feature: NetworkTypeFeature, slot: Int): Got {
        val loaded = loadState()
        val slotState = (loaded ?: NetworkTypeState()).slot(slot)
        val reading = readReading(slot)
        if (PhoneReadiness.isNotReady(reading)) return Got.NotReady
        val read = (reading as? MaskReading.Mask)?.bits
        val mask = read ?: slotState.baseline ?: return Got.Missing
        val blocked = if (loaded == null || read == null) null else blockedNow(slotState, feature, mask)
        return Got.Ok(Inputs(slotState, mask, blocked))
    }

    /** The stored state, read under the store lock. Null when it cannot be read or is not valid. */
    private suspend fun loadState(): NetworkTypeState? = storeLock.withLock { loadLocked() }

    /**
     * Stores [slotState] as the state of [slot], merged into the newest stored state under the store
     * lock, so the slots of other SIMs stay as their own changes left them. A stored state that is
     * not valid counts as empty. The caller holds the lock of [slot].
     */
    private suspend fun saveSlot(slot: Int, slotState: SlotState): Boolean = storeLock.withLock {
        val base = loadLocked() ?: NetworkTypeState()
        saveLocked(base.withSlot(slot, slotState))
    }

    /** The caller holds [storeLock]. */
    private suspend fun loadLocked(): NetworkTypeState? {
        cached?.let { return it }
        val reading = try {
            store.load()
        } catch (e: CancellationException) {
            currentCoroutineContext().ensureActive()
            log.warn("The network type state read was cancelled.", e)
            return null
        } catch (@Suppress("TooGenericExceptionCaught") e: Exception) {
            log.warn("The network type state cannot be read.", e)
            return null
        }
        return when (reading) {
            is StoreReading.Loaded -> reading.state.also { cached = it }
            is StoreReading.Invalid -> {
                log.warn("The network type state is not valid: ${reading.reason}")
                null
            }
        }
    }

    /** The caller holds [storeLock]. */
    private suspend fun saveLocked(state: NetworkTypeState): Boolean {
        val saved = try {
            withContext(NonCancellable) { store.save(state) }
        } catch (@Suppress("TooGenericExceptionCaught") e: Exception) {
            log.warn("The network type state was not stored.", e)
            false
        }
        // After a failed save the file holds the old state or nothing new: read it again next time.
        cached = if (saved) state else null
        return saved
    }

    private suspend fun readMask(slot: Int): Long? = (readReading(slot) as? MaskReading.Mask)?.bits

    /** The reading of the user-reason mask of [slot], or null when it did not answer or failed. Logs each problem. */
    private suspend fun readReading(slot: Int): MaskReading? {
        val reading = try {
            withTimeoutOrNull(readTimeout) { port.readUserMask(slot) }
        } catch (e: CancellationException) {
            currentCoroutineContext().ensureActive()
            log.warn("The mask read was cancelled.", e)
            return null
        } catch (@Suppress("TooGenericExceptionCaught") e: Exception) {
            log.warn("The mask read failed.", e)
            return null
        }
        when (reading) {
            null -> log.warn("The mask read did not answer in time.")
            is MaskReading.Mask -> Unit
            is MaskReading.Unavailable -> log.warn("The mask cannot be read: ${reading.reason}")
        }
        return reading
    }

    private suspend fun writeMask(slot: Int, mask: Long): MaskWriting = withContext(NonCancellable) {
        try {
            withTimeoutOrNull(writeTimeout) { port.writeUserMask(slot, mask) }
                ?: MaskWriting.Uncertain("No answer within $writeTimeout.")
        } catch (e: CancellationException) {
            MaskWriting.Uncertain("The write was cancelled after it started: ${e::class.java.simpleName}")
        } catch (@Suppress("TooGenericExceptionCaught") e: Exception) {
            MaskWriting.Uncertain("The write ended with an error after it started: ${e::class.java.simpleName}")
        }
    }

    private fun slotOf(target: Target): Int? =
        target.sim.index.takeIf { !target.sim.isDevice && it in 0..NetworkTypeState.MAX_SLOT }

    private fun contributionOf(feature: NetworkTypeFeature, value: String?): Long? =
        NetworkTypeBits.fromHex(value)?.takeIf { it and feature.allowedBits.inv() == 0L }

    private fun previousOf(feature: NetworkTypeFeature, plan: Plan): Long? =
        if (plan.previousAbsent) null else contributionOf(feature, plan.previousValue)

    private sealed interface Draft {
        data class Ok(val baseline: Long, val composite: Long) : Draft
        data class No(val reason: RefuseReason, val detail: String) : Draft
    }

    private sealed interface Change {
        /**
         * The mask is written (or already right). [readBack] is the mask read after it, or null.
         * [slotState] is the stored state of the slot after the write.
         */
        data class Written(val readBack: Long?, val slotState: SlotState) : Change {
            /** True when the mask read back after the change allows 2G. */
            fun allowsTwoG(): Boolean = readBack != null && readBack and NetworkTypeBits.TWO_G != 0L
        }
        data class Refused(val reason: RefuseReason, val detail: String) : Change
        data class NotWritten(val detail: String) : Change
        data class Uncertain(val detail: String) : Change
    }

    companion object {
        /** The mechanism name in the journal. */
        const val MECHANISM: String = "user_reason_mask"

        /** The GSM-only mask (GSM, EDGE and GPRS). Only a device test writes it; the controller never does. */
        const val GSM_ONLY: Long = NetworkTypeBits.GSM or NetworkTypeBits.EDGE or NetworkTypeBits.GPRS

        /** The longest time for one mask read. */
        val READ_TIMEOUT: Duration = 4.seconds

        /** The longest time for one mask write. */
        val WRITE_TIMEOUT: Duration = 5.seconds

        /**
         * The reason why [composite] must not be written, or null when it is safe. [baseline] is
         * the mask before the first change.
         */
        fun unsafeReason(composite: Long, baseline: Long): String? = when {
            composite <= 0L -> "The mask would allow no network type."
            composite == GSM_ONLY -> "The mask would be GSM only."
            baseline and NetworkTypeBits.SERVICE_KEEPERS != 0L && composite and NetworkTypeBits.SERVICE_KEEPERS == 0L ->
                "The mask would remove LTE and NR."
            else -> null
        }
    }
}
