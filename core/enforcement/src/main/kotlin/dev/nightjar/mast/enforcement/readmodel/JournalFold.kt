package dev.nightjar.mast.enforcement.readmodel

import dev.nightjar.mast.core.api.model.entity.JournalRecord
import dev.nightjar.mast.core.api.model.policy.JournalState
import dev.nightjar.mast.core.api.read.AppliedRow
import dev.nightjar.mast.core.api.read.AppliedState
import dev.nightjar.mast.core.api.read.ChangeEntry
import dev.nightjar.mast.core.api.read.ChangeOutcome
import dev.nightjar.mast.core.api.read.HeldReason
import dev.nightjar.mast.core.api.read.ReadLimits
import dev.nightjar.mast.core.api.service.control.CallContext
import dev.nightjar.mast.dal.api.plugin.SimSlot
import dev.nightjar.mast.enforcement.restore.RestoreEverything

/**
 * Folds journal records and the [JournalContext] into the rows and the change log of the screens.
 * Every function is pure: no I/O, no clock, no lock.
 *
 * What a record means:
 * - A committed record that is not a revert is a live change that a read-back confirmed.
 * - A committed revert, or a record that a later revert replaced, means the stock value is back:
 *   no live change.
 * - A failed record is a live change that did not apply.
 * - An aborted record changed nothing: it is no live change, and an older applied record of the
 *   same feature and SIM stays. In the log it is a held change (a call) or a failed one.
 * - A begun record is a change in flight. It is no live change, except while a call is active,
 *   when it waits for the call.
 * - A record of a research write is no live change: research writes are not permanent features.
 */
internal object JournalFold {
    /** The reason text of the log when the read-back differs and the record has no abort reason. */
    const val READBACK_DIFFERS: String = "readback_differs"

    /** The failure key of a change that the modem undoes at each start. */
    const val MODEM_RESTORES_VALUE: String = "modem_restores_value"

    /** The reason text of the log when a failed record has no abort reason and read back as expected. */
    const val APPLY_FAILED: String = "apply_failed"

    private const val ABSENT: String = "absent"

    /**
     * The starts of the abort reasons of a change whose write ran and did not give the value. A refused apply
     * (for example a 2G mask that the phone did not take before it loaded the SIM settings) wrote nothing and
     * waits for the event that makes the phone ready, so it is not in this list.
     */
    private val WROTE_AND_LOST: List<String> = listOf("apply_uncertain", "apply_failed")

    private data class Key(val featureId: String, val sim: SimSlot?)

    private fun simOf(sim: SimSlot?): SimSlot? = sim?.takeUnless { it.isDevice }

    private val newestFirst: Comparator<JournalRecord> =
        compareByDescending<JournalRecord> { it.begunMs }.thenByDescending { it.txnId.value.toULong() }

    /** The live changes, newest first, at most [ReadLimits.MAX_ITEMS]. */
    fun liveRows(records: List<JournalRecord>, context: JournalContext): List<AppliedRow> {
        val rows = LinkedHashMap<Key, AppliedRow>()
        records.asSequence()
            .filter { it.trigger != RestoreEverything.RESEARCH_TRIGGER }
            .groupBy { Key(it.featureId, simOf(it.sim)) }
            .forEach { (key, group) -> baseRow(key, group.sortedWith(newestFirst), context)?.let { rows[key] = it } }
        val withHolds = overlay(rows, context)
        return withHolds.sortedWith(compareByDescending<AppliedRow> { it.sinceMs }.thenBy { it.featureId }.thenBy { it.sim?.index ?: -1 })
            .take(ReadLimits.MAX_ITEMS)
    }

    /** The row that the newest decisive record of one feature and SIM gives, or null. */
    private fun baseRow(key: Key, sorted: List<JournalRecord>, context: JournalContext): AppliedRow? {
        // A failed revert of a change that a later revert closed is history: the change is back.
        val reverted = sorted.asSequence().filter { it.state == JournalState.REVERTED }.mapTo(HashSet()) { it.txnId }
        // The newest abort before the decisive record. It read the value that the phone had then.
        var aborted: JournalRecord? = null
        for (record in sorted) {
            if (record.state == JournalState.FAILED && record.revertOf?.let { it in reverted } == true) continue
            when (record.state) {
                JournalState.ABORTED -> {
                    if (aborted == null) aborted = record
                    continue
                }
                JournalState.BEGUN -> {
                    if (!context.callActive) continue
                    return row(key, record, AppliedState.HELD, held = HeldReason.CALL_ACTIVE)
                }
                JournalState.REVERTED -> return null
                JournalState.COMMITTED -> {
                    if (record.revertOf != null) return null
                    // A later change that was tried again and did not apply read another value than this commit
                    // wrote: the phone lost the value (for example at a modem restart). The change is not in force,
                    // so the row says failed, never applied.
                    aborted?.takeIf { lostValue(it, record) }?.let { abort ->
                        return row(key, abort, AppliedState.FAILED, failure = failureOf(abort))
                    }
                    // The modem puts its own value back at each start: the change can never hold.
                    if (record.featureId in context.modemRestored) {
                        return row(key, record, AppliedState.FAILED, failure = MODEM_RESTORES_VALUE)
                    }
                    val restart = needsRestart(record, context)
                    return if (restart) {
                        row(key, record, AppliedState.HELD, held = HeldReason.NEEDS_MODEM_RESTART)
                    } else {
                        row(key, record, AppliedState.APPLIED)
                    }
                }
                JournalState.FAILED -> return row(key, record, AppliedState.FAILED, failure = failureOf(record))
            }
        }
        return null
    }

    /**
     * True when [abort], newer than [commit], wrote to the phone (its write ran and did not give the value), read
     * a known value other than the value that [commit] wrote, and wanted the value of [commit] again. An abort
     * with an unknown old value proves nothing.
     */
    private fun lostValue(abort: JournalRecord, commit: JournalRecord): Boolean {
        val reason = abort.abortReason ?: return false
        if (WROTE_AND_LOST.none { reason.startsWith(it) }) return false
        if (abort.newValue != commit.newValue) return false
        return when {
            abort.prevAbsent -> commit.newValue != null
            abort.prevValue == null -> false
            else -> abort.prevValue != commit.newValue
        }
    }

    private fun needsRestart(record: JournalRecord, context: JournalContext): Boolean {
        val started = context.modemStartedMs ?: return false
        val committed = record.committedMs ?: return false
        return record.featureId in context.restartRequired && started < committed
    }

    private fun row(
        key: Key,
        record: JournalRecord,
        state: AppliedState,
        held: HeldReason? = null,
        failure: String? = null,
    ): AppliedRow = AppliedRow(
        featureId = key.featureId,
        sim = key.sim,
        state = state,
        sinceMs = record.begunMs.coerceAtLeast(0L),
        readbackMs = if (state == AppliedState.FAILED) null else record.committedMs?.coerceAtLeast(0L),
        heldReason = held,
        failureReason = failure,
        txnId = record.txnId,
    ).let { built ->
        // An applied row always carries a read-back time: a committed record is read back.
        if (state == AppliedState.APPLIED && built.readbackMs == null) built.copy(readbackMs = built.sinceMs) else built
    }

    /** Puts the holds and the pauses over the rows, and adds a row for a hold with no record. */
    private fun overlay(base: Map<Key, AppliedRow>, context: JournalContext): List<AppliedRow> {
        val rows = LinkedHashMap(base)
        for (pause in context.paused) {
            val matches = matching(rows.keys, pause.featureId, simOf(pause.sim))
            if (matches.isEmpty()) {
                rows[Key(pause.featureId, simOf(pause.sim))] = AppliedRow(
                    featureId = pause.featureId,
                    sim = simOf(pause.sim),
                    state = AppliedState.PAUSED,
                    sinceMs = pause.sinceMs,
                )
            }
            for (key in matches) {
                rows[key]?.let { rows[key] = it.copy(state = AppliedState.PAUSED, heldReason = null, failureReason = null) }
            }
        }
        for (hold in context.held) {
            val matches = matching(rows.keys, hold.featureId, simOf(hold.sim))
            if (matches.isEmpty()) {
                rows[Key(hold.featureId, simOf(hold.sim))] = AppliedRow(
                    featureId = hold.featureId,
                    sim = simOf(hold.sim),
                    state = AppliedState.HELD,
                    sinceMs = hold.sinceMs,
                    heldReason = hold.reason,
                )
            }
            for (key in matches) {
                val current = rows[key] ?: continue
                // A pause is newer information than a wait: the phone changed the value after NightJar did.
                if (current.state == AppliedState.PAUSED) continue
                rows[key] = current.copy(
                    state = AppliedState.HELD,
                    heldReason = hold.reason,
                    failureReason = null,
                )
            }
        }
        return rows.values.toList()
    }

    /** The row keys that a hold of [featureId] on [sim] covers. A null [sim] covers every SIM of the feature. */
    private fun matching(keys: Set<Key>, featureId: String, sim: SimSlot?): List<Key> =
        keys.filter { it.featureId == featureId && (sim == null || it.sim == sim || it.sim == null) }

    /** The number of live changes that Restore everything puts back: every live change that is not failed. */
    fun revertibleCount(rows: List<AppliedRow>): Int = rows.count { it.state != AppliedState.FAILED }

    /** The change log, newest first. A record in flight is no entry, except while a call is active. */
    fun entries(records: List<JournalRecord>, context: JournalContext): List<ChangeEntry> =
        records.asSequence()
            .sortedWith(newestFirst)
            .mapNotNull { entryOf(it, context) }
            .toList()

    private fun entryOf(record: JournalRecord, context: JournalContext): ChangeEntry? {
        val attribution = ChangeAttribution.of(record.trigger)
        val sim = simOf(record.sim)
        val from = when {
            record.prevAbsent -> ABSENT
            else -> record.prevValue?.takeIf { it.isNotEmpty() }
        }
        val to = record.newValue?.takeIf { it.isNotEmpty() } ?: ABSENT
        fun entry(outcome: ChangeOutcome, readback: Long? = null, held: HeldReason? = null, failure: String? = null) =
            ChangeEntry(
                atMs = record.begunMs.coerceAtLeast(0L),
                featureId = record.featureId,
                sim = sim,
                fromValue = from,
                toValue = to,
                source = attribution.source,
                sourceDetail = attribution.detail,
                outcome = outcome,
                readbackMs = readback,
                heldReason = held,
                failureReason = failure,
                txnId = record.txnId,
            )
        return when (record.state) {
            JournalState.BEGUN ->
                if (context.callActive) entry(ChangeOutcome.HELD, held = HeldReason.CALL_ACTIVE) else null
            JournalState.COMMITTED, JournalState.REVERTED ->
                entry(ChangeOutcome.READ_BACK, readback = (record.committedMs ?: record.begunMs).coerceAtLeast(0L))
            JournalState.FAILED -> entry(ChangeOutcome.FAILED, failure = failureOf(record))
            JournalState.ABORTED -> {
                val reason = record.abortReason.orEmpty()
                if (reason == CallContext.NO_CHANGE_DURING_CALL) {
                    entry(ChangeOutcome.HELD, held = HeldReason.CALL_ACTIVE)
                } else {
                    entry(ChangeOutcome.FAILED, failure = failureKey(reason) ?: APPLY_FAILED)
                }
            }
        }
    }

    private val KEY_HEAD: Regex = Regex("^([a-z][a-z0-9_]*)(?:$|:| \\()")

    /**
     * The key of a journal reason text, or null when the text holds no key. The runtime writes a reason
     * as a key, then a colon or a bracket and English detail, for example `readback_mismatch (undone):
     * actual=ff`. Only the key goes to the screen, which turns it into words. A text that starts with an
     * English sentence has no key. Values in the detail never leave this function.
     */
    internal fun failureKey(reason: String?): String? = reason?.trim()?.let { KEY_HEAD.find(it)?.groupValues?.get(1) }

    /** The reason code of a failed record: the abort reason, or why the read-back is not the new value. */
    private fun failureOf(record: JournalRecord): String {
        failureKey(record.abortReason)?.let { return it }
        val readback = record.readback
        return if (readback != null && readback != record.newValue) READBACK_DIFFERS else APPLY_FAILED
    }
}
