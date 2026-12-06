package dev.nightjar.mast.enforcement.restore

import dev.nightjar.mast.core.api.action.ActionPlugin
import dev.nightjar.mast.core.api.model.entity.JournalRecord
import dev.nightjar.mast.core.api.service.control.blocksChanges
import dev.nightjar.mast.core.api.service.control.CallContext
import dev.nightjar.mast.core.api.service.control.RestorePreviewItem
import dev.nightjar.mast.core.api.service.control.RestoreProgress
import dev.nightjar.mast.core.api.service.platform.Clock
import dev.nightjar.mast.core.api.store.JournalStore
import dev.nightjar.mast.dal.api.plugin.SimSlot
import dev.nightjar.mast.dal.api.plugin.TxnId
import dev.nightjar.mast.enforcement.R
import dev.nightjar.mast.enforcement.runtime.AndroidEnforcementLog
import dev.nightjar.mast.enforcement.runtime.EnforcementLog
import dev.nightjar.mast.enforcement.runtime.TargetLocks
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.util.Optional
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Puts the protection into the paused state ("enforcement paused": the desired state is the OS
 * defaults) until the user resumes it. The app binds it to the policy. Returns false when the
 * pause could not be committed.
 */
fun interface EnforcementPause {
    suspend fun pause(): Boolean
}

/**
 * Asks the root bridge to put back every open entry of its own mutation log (the bridge
 * restore-all). Returns true when the bridge
 * answered and restored every entry. The app binds it to the bridge.
 */
fun interface ModemRestoreAll {
    suspend fun restoreAll(): Boolean
}

/**
 * Ends every automatic tower block that the app made, and records that the app never blocks those
 * towers again in the area where they are now. Restore everything calls it right after the pause,
 * before it reads the journal. The block of a tower that the user marked by hand is not an app block
 * and stays under the pause. The app binds it to the auto-block coordinator.
 */
fun interface AppBlockRelease {
    /** Releases the app blocks. Returns when the list of blocks is empty and the release is stored. */
    suspend fun releaseAppBlocks()
}

/**
 * Restore everything: one tap puts every setting that NightJar changed back to its stock value,
 * and reads each revert back.
 *
 * 1. Pause the protection first, so that no reconcile run applies a change again during or after
 *    the restore.
 * 2. Read the whole journal and group the open changes by setting ([OpenChain]). Each setting
 *    goes back once, in one write, to the value it had before the first open NightJar change, as
 *    its own journal transaction with the trigger `restore_all` through [JournalReverter]. A
 *    setting that already has that value is not written. Records are never replayed one by one,
 *    so a value that a NightJar change set is never written again. While a call is active, the
 *    reverter skips each setting (the one call rule), the items say so, and the user taps
 *    Restore everything again after the call. The pause stays.
 * 3. A failed revert does not stop the run. The item is listed with the guide link, and the run is
 *    not reported as complete.
 * 4. When the journal cannot be read, the app does not know its changes. Then the bridge
 *    restore-all ([ModemRestoreAll]) puts back every modem change that the bridge logged, so the
 *    modem still goes back to stock. The run is not reported as complete. The bridge replays its
 *    log entry by entry, so it is only this fallback, not a step of every run.
 *
 * Only one run at a time: a second request waits for the first to end.
 */
@Singleton
class RestoreEverything internal constructor(
    private val journal: JournalStore,
    actions: Set<ActionPlugin>,
    private val pause: EnforcementPause?,
    private val log: EnforcementLog,
    private val reverter: JournalReverter,
    private val modemRestore: ModemRestoreAll? = null,
    private val calls: CallContext = CallContext.NONE,
    private val appBlocks: AppBlockRelease? = null,
) {
    @Inject
    constructor(
        journal: JournalStore,
        actions: Set<@JvmSuppressWildcards ActionPlugin>,
        pause: Optional<EnforcementPause>,
        clock: Clock,
        log: AndroidEnforcementLog,
        modemRestore: Optional<ModemRestoreAll> = Optional.empty(),
        targetLocks: TargetLocks = TargetLocks(),
        calls: CallContext = CallContext.NONE,
        appBlocks: Optional<AppBlockRelease> = Optional.empty(),
    ) : this(
        journal = journal,
        actions = actions,
        pause = pause.orElse(null),
        log = log,
        reverter = JournalReverter(journal, clock, log, ReverterConfig.DEFAULT, targetLocks = targetLocks, calls = calls),
        modemRestore = modemRestore.orElse(null),
        calls = calls,
        appBlocks = appBlocks.orElse(null),
    )

    private val byId: Map<String, ActionPlugin> = actions.associateBy { it.meta.id }
    private val runLock = Mutex()
    private val lastFlow = MutableStateFlow<RestoreResult?>(null)

    /** The result of the last run, with one item per record, for the result list. */
    val lastResult: StateFlow<RestoreResult?> = lastFlow.asStateFlow()

    /**
     * Runs a restore and reports the progress, as the enforcement control's restore everything
     * needs. The flow ends after the value with `finished` true.
     */
    fun restoreEverything(): Flow<RestoreProgress> = channelFlow {
        restore { progress -> send(progress) }
    }

    /**
     * The settings that [restore] would put back now, one for each open chain, from the same read of the
     * journal. Changes nothing and does not pause. Null when the journal cannot be read.
     */
    suspend fun preview(): List<RestorePreviewItem>? = readChains()?.map { chain ->
        val stock = chain.oldest
        RestorePreviewItem(
            featureId = chain.newest.featureId,
            target = chain.newest.target,
            simIndex = chain.newest.sim?.index,
            currentValue = chain.newest.newValue,
            stockValue = stock.prevValue,
            stockSaved = stock.prevAbsent || stock.prevValue != null,
            actionId = chain.newest.actionId,
        )
    }

    /**
     * Shows a restore that the bridge ran on its own, outside the app: it put back the entries of
     * an earlier run when it started. The result list then shows it like the result of a restore
     * everything run. [restored] entries are back at their previous value and [failed] are not.
     * It does not wait for a running restore: a newer run of the app replaces it.
     */
    fun showOutOfAppRestore(restored: Int, failed: Int) {
        if (restored <= 0 && failed <= 0) return
        lastFlow.value = RestoreResult(
            items = emptyList(),
            paused = false,
            journalRead = true,
            outOfApp = OutOfAppRestore(restored = restored.coerceAtLeast(0), failed = failed.coerceAtLeast(0)),
        )
    }

    /** Runs a restore. [onProgress] gets each step. It never throws, except on a cancellation. */
    suspend fun restore(
        onProgress: suspend (RestoreProgress) -> Unit = {},
    ): RestoreResult = runLock.withLock {
        val paused = pauseSafely()
        releaseAppBlocksSafely()
        val chains = readChains()
        if (chains == null) {
            // The bridge restore-all is a modem change too: it waits for the end of a call.
            if (!calls.blocksChanges) restoreModemFallback()
            val result = RestoreResult(emptyList(), paused = paused, journalRead = false)
            onProgress(RestoreProgress(0, 0, emptyList(), null, finished = true))
            lastFlow.value = result
            return@withLock result
        }
        val total = chains.sumOf { it.records.size }
        val items = mutableListOf<RestoreItem>()
        val failed = mutableListOf<TxnId>()
        var reverted = 0
        for (chain in chains) {
            onProgress(RestoreProgress(total, reverted, failed.toList(), chain.newest.txnId, finished = false))
            val chainItems = restoreChain(chain)
            items += chainItems
            for (item in chainItems) {
                if (item.status.succeeded) reverted += 1 else failed += item.txn
            }
        }
        val result = RestoreResult(items, paused = paused, journalRead = true)
        onProgress(RestoreProgress(total, reverted, failed.toList(), null, finished = true))
        lastFlow.value = result
        result
    }

    /**
     * Puts back the open changes of [sim] whose mechanism is one of [mechanisms], each setting once
     * to the value it had before the first open NightJar change, as its own journal transaction
     * with the trigger [SELF_HEAL_TRIGGER]. It does not pause the protection: the caller decides
     * what keeps the change from being applied again. While a call is active nothing is reverted
     * (the one call rule). A failed revert does not stop the run.
     *
     * It waits while a restore runs. It never throws, except on a cancellation. Returns the
     * results, one item for each record, and an empty list when the journal cannot be read.
     */
    suspend fun restoreSim(sim: SimSlot, mechanisms: Set<String>): List<RestoreItem> = runLock.withLock {
        restoreSimInRevert(sim, mechanisms) ?: emptyList()
    }

    /**
     * [restoreSim] without the run lock, for a put-back that runs inside the revert of another
     * setting: the voice guard puts VoLTE back when the 2G block of the SIM is reverted. That revert
     * can run inside a Restore everything run or inside [restoreSim], which hold the run lock. The
     * run lock does not nest, so a put-back that took it would wait for the run that waits for the
     * put-back, until the revert timeout ends the revert.
     *
     * Each setting is still reverted under its own setting lock ([TargetLocks]), so the put-back
     * never runs in the middle of another change or revert of that setting. A setting that a
     * parallel run puts back first has no open change left, and the later run reports it as
     * already back. Returns null when the journal cannot be read: then nothing is known about the
     * open changes, and the caller must not treat the SIM as clean. It never throws, except on a
     * cancellation.
     */
    internal suspend fun restoreSimInRevert(sim: SimSlot, mechanisms: Set<String>): List<RestoreItem>? {
        val chains = readChains() ?: return null
        val items = mutableListOf<RestoreItem>()
        for (chain in chains) {
            if (chain.newest.sim != sim || chain.newest.mechanism !in mechanisms) continue
            items += restoreChain(chain, SELF_HEAL_TRIGGER)
        }
        return items
    }

    /**
     * The features with open changes of [sim] in [mechanisms], or null when the journal cannot be
     * read. A put-back reads this first, so it can turn the features off in the user's settings
     * before it reverts them.
     */
    suspend fun openFeatures(sim: SimSlot, mechanisms: Set<String>): Set<String>? = runLock.withLock {
        val chains = readChains() ?: return@withLock null
        chains.filter { it.newest.sim == sim && it.newest.mechanism in mechanisms }
            .mapTo(LinkedHashSet()) { it.newest.featureId }
    }

    /**
     * Puts one setting back to its stock value: every open change of [featureId] by the action
     * [actionId] on [sim] ([SimSlot.DEVICE] for a setting without a SIM), in one journalled revert
     * with the trigger [trigger]. The policy calls it when a feature is switched off, for example
     * when the user leaves a level that wanted it. A setting with only research writes open is left as it is.
     *
     * - No open change: [RevertOutcome.NotCommitted], nothing is written. NightJar changes only what
     *   it changed itself.
     * - The setting already holds the stock value: the records are marked reverted and nothing is
     *   written ([RevertOutcome.AlreadyPrevious]).
     * - While a call is active nothing is reverted ([RevertOutcome.SkippedForCall]).
     *
     * It takes no run lock: the setting lock of the reverter keeps it apart from a restore run, and
     * a setting that the run put back first has no open change left. It never throws, except on a
     * cancellation.
     */
    suspend fun revertSetting(featureId: String, actionId: String, sim: SimSlot, trigger: String): RevertOutcome {
        val action = byId[actionId]?.takeIf { it.featureId == featureId }
            ?: return RevertOutcome.Failed("no action $actionId for $featureId")
        val chain = try {
            JournalPages.chainOf(journal, ChainKey(featureId, actionId, sim))
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            log.warn("revert: the journal cannot be read.", e)
            return RevertOutcome.Failed("the journal cannot be read")
        } ?: return RevertOutcome.NotCommitted
        // A setting whose open changes are all research writes has nothing for the policy to put back.
        if (chain.records.all { it.trigger == RESEARCH_TRIGGER }) return RevertOutcome.NotCommitted
        return reverter.revertChain(chain, action, trigger)
    }

    private suspend fun restoreChain(chain: OpenChain, trigger: String = TRIGGER): List<RestoreItem> {
        val newest = chain.newest
        val action = byId[newest.actionId]?.takeIf { it.featureId == newest.featureId }
            ?: return chain.records.map { item(it, RestoreStatus.NO_ACTION, null) }
        val (status, detail) = when (val outcome = reverter.revertChain(chain, action, trigger)) {
            is RevertOutcome.Reverted -> RestoreStatus.REVERTED to null
            RevertOutcome.AlreadyPrevious -> RestoreStatus.ALREADY_PREVIOUS to null
            RevertOutcome.SkippedForCall -> RestoreStatus.SKIPPED_FOR_CALL to null
            // The open changes of this setting are not the ones that the run read: the journal moved
            // on. Report it as not restored, never as a success.
            RevertOutcome.NotCommitted -> RestoreStatus.FAILED to "the open changes moved on during the restore"
            is RevertOutcome.Failed -> RestoreStatus.FAILED to outcome.reason
        }
        return chain.records.map { item(it, status, detail) }
    }

    /** The bridge restore-all when the journal cannot be read. It never throws, except on a cancellation. */
    private suspend fun restoreModemFallback() {
        val restore = modemRestore ?: return
        val done = try {
            restore.restoreAll()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            log.warn("restore: the bridge restore-all threw.", e)
            false
        }
        if (!done) log.warn("restore: the journal cannot be read and the bridge restore-all did not restore everything.")
    }

    private suspend fun pauseSafely(): Boolean = try {
        pause?.pause() == true
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        log.warn("restore: the pause failed.", e)
        false
    }

    /**
     * Ends the automatic tower blocks that the app made, so that nothing blocks the same towers again
     * in this area after the run. A failure is logged and never stops the run.
     */
    private suspend fun releaseAppBlocksSafely() {
        try {
            appBlocks?.releaseAppBlocks()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            log.warn("restore: the automatic tower blocks were not released.", e)
        }
    }

    /**
     * The open changes of the whole journal, by setting, newest setting first. A research write is
     * left out: it has no restore, so Restore everything never lists it or puts it back.
     */
    private suspend fun readChains(): List<OpenChain>? = try {
        OpenChain.group(JournalPages.openRecords(journal).filter { it.trigger != RESEARCH_TRIGGER })
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        log.warn("restore: the journal cannot be read.", e)
        null
    }

    private fun item(record: JournalRecord, status: RestoreStatus, detail: String?): RestoreItem = RestoreItem(
        txn = record.txnId,
        featureId = record.featureId,
        actionId = record.actionId,
        mechanism = record.mechanism,
        sim = record.sim,
        status = status,
        detail = detail,
    )

    companion object {
        /** The journal trigger of a restore-everything revert. */
        const val TRIGGER: String = "restore_all"

        /** The journal trigger of a research write. The same text as the research feature uses. */
        const val RESEARCH_TRIGGER: String = "research"

        /** The journal trigger of the revert that the user starts from the service lost notice. */
        const val SELF_HEAL_TRIGGER: String = "self_heal"
    }
}

/** What happened to one record. [label] is its string resource. */
enum class RestoreStatus(val label: Int) {
    REVERTED(R.string.enforcement_restore_item_reverted),
    ALREADY_PREVIOUS(R.string.enforcement_restore_item_already),
    FAILED(R.string.enforcement_restore_item_failed),
    NO_ACTION(R.string.enforcement_restore_item_no_action),
    SKIPPED_FOR_CALL(R.string.enforcement_restore_item_call),
    ;

    /** True when the setting holds its previous value now. */
    val succeeded: Boolean
        get() = this == REVERTED || this == ALREADY_PREVIOUS
}

/**
 * One record in the result list.
 *
 * @property showGuide true when the user needs the manual restore guide for this setting.
 * @property detail why the revert failed, for the details view.
 */
data class RestoreItem(
    val txn: TxnId,
    val featureId: String,
    val actionId: String,
    val mechanism: String,
    val sim: SimSlot?,
    val status: RestoreStatus,
    val detail: String?,
) {
    val showGuide: Boolean
        get() = status == RestoreStatus.FAILED || status == RestoreStatus.NO_ACTION
}

/**
 * The result of one restore.
 *
 * @property paused true when the protection is paused, so nothing is applied again.
 * @property journalRead false when the journal could not be read; then nothing was reverted.
 */
data class RestoreResult(
    val items: List<RestoreItem>,
    val paused: Boolean,
    val journalRead: Boolean,
    val outOfApp: OutOfAppRestore? = null,
) {
    /**
     * True only when the pause holds and every record is back at its previous value. A restore that
     * the bridge ran outside the app is complete when it left no entry unrestored.
     */
    val complete: Boolean
        get() = if (outOfApp != null) outOfApp.failed == 0 else paused && journalRead && items.all { it.status.succeeded }

    /** The summary text resource of the result screen. */
    val summary: Int
        get() = when {
            outOfApp != null -> if (outOfApp.failed == 0) {
                R.string.enforcement_restore_out_of_app_done
            } else {
                R.string.enforcement_restore_out_of_app_incomplete
            }
            items.any { it.status == RestoreStatus.SKIPPED_FOR_CALL } -> R.string.enforcement_restore_call_active
            !paused -> R.string.enforcement_restore_pause_failed
            complete -> R.string.enforcement_restore_done
            else -> R.string.enforcement_restore_incomplete
        }
}

/**
 * The counts of a restore that the bridge ran outside the app, when it started.
 *
 * @property restored how many entries are back at their previous value.
 * @property failed how many entries are not restored.
 */
data class OutOfAppRestore(val restored: Int, val failed: Int)
