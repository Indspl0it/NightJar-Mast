package dev.nightjar.mast.enforcement.readmodel

import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.core.api.model.entity.JournalRecord
import dev.nightjar.mast.core.api.model.policy.JournalState
import dev.nightjar.mast.core.api.read.AppliedState
import dev.nightjar.mast.core.api.read.ChangeOutcome
import dev.nightjar.mast.core.api.read.ChangeSource
import dev.nightjar.mast.core.api.read.HeldReason
import dev.nightjar.mast.core.api.service.control.CallContext
import dev.nightjar.mast.dal.api.plugin.SimSlot
import dev.nightjar.mast.dal.api.plugin.TxnId
import org.junit.Test

internal fun journalRecord(
    txn: Long,
    feature: String = "block_2g",
    sim: SimSlot? = SimSlot(0),
    state: JournalState = JournalState.COMMITTED,
    trigger: String = "user",
    begunMs: Long = 1_000L * txn,
    committedMs: Long? = if (state == JournalState.COMMITTED || state == JournalState.REVERTED) begunMs + 500L else null,
    prev: String? = "00",
    next: String? = "01",
    readback: String? = if (state == JournalState.COMMITTED) next else null,
    abortReason: String? = if (state == JournalState.ABORTED) "refused" else null,
    revertOf: Long? = null,
    prevAbsent: Boolean = false,
): JournalRecord = JournalRecord(
    txnId = TxnId(txn),
    featureId = feature,
    actionId = "$feature.action",
    mechanism = "setting",
    target = "target",
    sim = sim,
    prevValue = if (prevAbsent) null else prev,
    prevAbsent = prevAbsent,
    newValue = next,
    readback = readback,
    state = state,
    trigger = trigger,
    abortReason = abortReason,
    revertOf = revertOf?.let { TxnId(it) },
    begunMs = begunMs,
    committedMs = committedMs,
    revertedMs = if (state == JournalState.REVERTED) begunMs + 900L else null,
)

class JournalFoldTest {
    private val none = JournalContext()

    @Test
    fun `a committed change is applied with the commit time as read-back time`() {
        val rows = JournalFold.liveRows(listOf(journalRecord(1)), none)

        assertThat(rows).hasSize(1)
        assertThat(rows[0].state).isEqualTo(AppliedState.APPLIED)
        assertThat(rows[0].sinceMs).isEqualTo(1_000L)
        assertThat(rows[0].readbackMs).isEqualTo(1_500L)
        assertThat(rows[0].txnId).isEqualTo(TxnId(1))
    }

    @Test
    fun `a committed revert leaves no live change`() {
        val applied = journalRecord(1, state = JournalState.REVERTED)
        val revert = journalRecord(2, trigger = "restore_all", revertOf = 1, prev = "01", next = "00")

        assertThat(JournalFold.liveRows(listOf(applied, revert), none)).isEmpty()
    }

    @Test
    fun `a failed revert of a change that a later revert closed leaves no live change`() {
        val applied = journalRecord(1, prev = "02", next = "03", state = JournalState.REVERTED)
        val failedRevert = journalRecord(
            2,
            revertOf = 1,
            prev = "03",
            next = "02",
            state = JournalState.FAILED,
            readback = "00",
            abortReason = "revert failed: reverted: actual=00",
        )

        assertThat(JournalFold.liveRows(listOf(applied, failedRevert), none)).isEmpty()
    }

    @Test
    fun `a failed revert of a change that is still open stays failed`() {
        val applied = journalRecord(1, prev = "02", next = "03")
        val failedRevert = journalRecord(
            2,
            revertOf = 1,
            prev = "03",
            next = "02",
            state = JournalState.FAILED,
            readback = "00",
            abortReason = "revert failed: reverted: actual=00",
        )

        val rows = JournalFold.liveRows(listOf(applied, failedRevert), none)

        assertThat(rows.single().state).isEqualTo(AppliedState.FAILED)
    }

    @Test
    fun `a new change after a revert is live again`() {
        val applied = journalRecord(1, state = JournalState.REVERTED)
        val revert = journalRecord(2, revertOf = 1, prev = "01", next = "00")
        val again = journalRecord(3)

        val rows = JournalFold.liveRows(listOf(applied, revert, again), none)

        assertThat(rows.map { it.txnId }).containsExactly(TxnId(3))
    }

    @Test
    fun `a failed change shows its abort reason`() {
        val failed = journalRecord(1, state = JournalState.FAILED, abortReason = "readback_mismatch")

        val row = JournalFold.liveRows(listOf(failed), none).single()

        assertThat(row.state).isEqualTo(AppliedState.FAILED)
        assertThat(row.failureReason).isEqualTo("readback_mismatch")
        assertThat(row.heldReason).isNull()
    }

    @Test
    fun `a failed change with no reason names the read-back that differs`() {
        val differs = journalRecord(1, state = JournalState.FAILED, abortReason = null, readback = "02")
        val unread = journalRecord(2, feature = "other", state = JournalState.FAILED, abortReason = null, readback = null)

        val rows = JournalFold.liveRows(listOf(differs, unread), none).associateBy { it.featureId }

        assertThat(rows.getValue("block_2g").failureReason).isEqualTo(JournalFold.READBACK_DIFFERS)
        assertThat(rows.getValue("other").failureReason).isEqualTo(JournalFold.APPLY_FAILED)
    }

    @Test
    fun `a failure reason is a key and never English text or a value`() {
        val text = "readback_mismatch (undone): actual=ff"
        val failed = journalRecord(1, state = JournalState.FAILED, abortReason = text)
        val aborted = journalRecord(2, feature = "b", state = JournalState.ABORTED, abortReason = "hook_not_linked: the hook is down")
        val sentence = journalRecord(3, feature = "c", state = JournalState.FAILED, abortReason = "The value moved: 01 to 02")

        assertThat(JournalFold.liveRows(listOf(failed), none).single().failureReason).isEqualTo("readback_mismatch")
        val entries = JournalFold.entries(listOf(failed, aborted, sentence), none).associateBy { it.featureId }
        assertThat(entries.getValue("block_2g").failureReason).isEqualTo("readback_mismatch")
        assertThat(entries.getValue("b").failureReason).isEqualTo("hook_not_linked")
        assertThat(entries.getValue("c").failureReason).isEqualTo(JournalFold.APPLY_FAILED)
    }

    @Test
    fun `the key of a reason follows a colon, a bracket or the end`() {
        assertThat(JournalFold.failureKey("emergency_veto")).isEqualTo("emergency_veto")
        assertThat(JournalFold.failureKey(" refused: x ")).isEqualTo("refused")
        assertThat(JournalFold.failureKey("a (b)")).isEqualTo("a")
        assertThat(JournalFold.failureKey("the value moved")).isNull()
        assertThat(JournalFold.failureKey("")).isNull()
        assertThat(JournalFold.failureKey(null)).isNull()
        assertThat(JournalFold.failureKey("Refused")).isNull()
    }

    @Test
    fun `an aborted change changes nothing and an older applied change stays`() {
        val applied = journalRecord(1)
        val aborted = journalRecord(2, state = JournalState.ABORTED, abortReason = "hook_not_linked")

        val rows = JournalFold.liveRows(listOf(applied, aborted), none)

        assertThat(rows.single().state).isEqualTo(AppliedState.APPLIED)
        assertThat(rows.single().txnId).isEqualTo(TxnId(1))
    }

    @Test
    fun `a change that the phone lost and that did not apply again is failed, never applied`() {
        // The 2G block was applied, the modem restart put another mask back, and the new write did not hold.
        val applied = journalRecord(1, prev = "0000000000000400", next = "000000000000844b")
        val retried = journalRecord(
            2,
            state = JournalState.ABORTED,
            prev = "0000000000000400",
            next = "000000000000844b",
            abortReason = "apply_uncertain: the value did not change.",
        )

        val row = JournalFold.liveRows(listOf(applied, retried), none).single()

        // Before the fix the abort was skipped and the row said applied while the phone had the old mask.
        assertThat(row.state).isEqualTo(AppliedState.FAILED)
        assertThat(row.txnId).isEqualTo(TxnId(2))
        assertThat(row.failureReason).isEqualTo("apply_uncertain")
    }

    @Test
    fun `a write that the phone did not take yet is no failure of the applied change`() {
        val applied = journalRecord(1, prev = "0000000000000400", next = "000000000000844b")
        val notTaken = journalRecord(
            2,
            state = JournalState.ABORTED,
            prev = "0000000000000400",
            next = "000000000000844b",
            abortReason = "apply_refused (not_available: phone_not_ready: the phone has not loaded the SIM settings)",
        )

        // The write waits for the event that says the phone is ready; it wrote nothing.
        assertThat(JournalFold.liveRows(listOf(applied, notTaken), none).single().state).isEqualTo(AppliedState.APPLIED)
    }

    @Test
    fun `a change that the modem puts back at its start is failed, not a wait for a restart`() {
        val applied = journalRecord(1, feature = "lpp_gating")
        val context = JournalContext(
            modemStartedMs = 0L,
            restartRequired = setOf("lpp_gating"),
            modemRestored = setOf("lpp_gating"),
        )

        val row = JournalFold.liveRows(listOf(applied), context).single()

        // Before the fix the row asked for a modem restart, and each restart gave a new write and a new ask.
        assertThat(row.state).isEqualTo(AppliedState.FAILED)
        assertThat(row.heldReason).isNull()
        assertThat(row.failureReason).isEqualTo(JournalFold.MODEM_RESTORES_VALUE)
    }

    @Test
    fun `an aborted change alone is not a live change`() {
        assertThat(JournalFold.liveRows(listOf(journalRecord(1, state = JournalState.ABORTED)), none)).isEmpty()
    }

    @Test
    fun `a change in flight is not live unless a call is active`() {
        val begun = journalRecord(1, state = JournalState.BEGUN)

        assertThat(JournalFold.liveRows(listOf(begun), none)).isEmpty()
        val held = JournalFold.liveRows(listOf(begun), JournalContext(callActive = true)).single()
        assertThat(held.state).isEqualTo(AppliedState.HELD)
        assertThat(held.heldReason).isEqualTo(HeldReason.CALL_ACTIVE)
    }

    @Test
    fun `a change in flight leaves the older applied change in place`() {
        val applied = journalRecord(1)
        val begun = journalRecord(2, state = JournalState.BEGUN)

        assertThat(JournalFold.liveRows(listOf(applied, begun), none).single().state).isEqualTo(AppliedState.APPLIED)
    }

    @Test
    fun `a hold turns an applied change into a held one and keeps the read-back time`() {
        val ctx = JournalContext(held = listOf(HeldChange("block_2g", null, HeldReason.WAITING_FOR_HOOK, 9_000L)))

        val row = JournalFold.liveRows(listOf(journalRecord(1)), ctx).single()

        assertThat(row.state).isEqualTo(AppliedState.HELD)
        assertThat(row.heldReason).isEqualTo(HeldReason.WAITING_FOR_HOOK)
        assertThat(row.readbackMs).isEqualTo(1_500L)
        assertThat(row.sinceMs).isEqualTo(1_000L)
    }

    @Test
    fun `a hold for one SIM leaves the other SIM alone`() {
        val ctx = JournalContext(held = listOf(HeldChange("block_2g", SimSlot(1), HeldReason.CALL_ACTIVE, 9_000L)))
        val sim0 = journalRecord(1, sim = SimSlot(0))
        val sim1 = journalRecord(2, sim = SimSlot(1))

        val rows = JournalFold.liveRows(listOf(sim0, sim1), ctx).associateBy { it.sim }

        assertThat(rows.getValue(SimSlot(0)).state).isEqualTo(AppliedState.APPLIED)
        assertThat(rows.getValue(SimSlot(1)).state).isEqualTo(AppliedState.HELD)
    }

    @Test
    fun `a hold for a change that never started gets its own row`() {
        val ctx = JournalContext(held = listOf(HeldChange("require_encryption", null, HeldReason.WAITING_FOR_HOOK, 7_000L)))

        val row = JournalFold.liveRows(emptyList(), ctx).single()

        assertThat(row.featureId).isEqualTo("require_encryption")
        assertThat(row.sim).isNull()
        assertThat(row.sinceMs).isEqualTo(7_000L)
        assertThat(row.readbackMs).isNull()
        assertThat(row.txnId).isNull()
    }

    @Test
    fun `a pause beats a hold and a failure`() {
        val ctx = JournalContext(
            held = listOf(HeldChange("block_2g", null, HeldReason.WAITING_FOR_HOOK, 9_000L)),
            paused = listOf(PausedChange("block_2g", SimSlot(0), 8_000L)),
        )
        val failed = journalRecord(1, state = JournalState.FAILED, abortReason = "x")

        val row = JournalFold.liveRows(listOf(failed), ctx).single()

        assertThat(row.state).isEqualTo(AppliedState.PAUSED)
        assertThat(row.heldReason).isNull()
        assertThat(row.failureReason).isNull()
    }

    @Test
    fun `a change that needs a modem restart waits until the modem starts after the commit`() {
        val record = journalRecord(1, feature = "apply_later")
        val needs = JournalContext(restartRequired = setOf("apply_later"), modemStartedMs = 1_000L)
        val done = JournalContext(restartRequired = setOf("apply_later"), modemStartedMs = 2_000L)
        val unknown = JournalContext(restartRequired = setOf("apply_later"), modemStartedMs = null)

        assertThat(JournalFold.liveRows(listOf(record), needs).single().heldReason)
            .isEqualTo(HeldReason.NEEDS_MODEM_RESTART)
        assertThat(JournalFold.liveRows(listOf(record), done).single().state).isEqualTo(AppliedState.APPLIED)
        assertThat(JournalFold.liveRows(listOf(record), unknown).single().state).isEqualTo(AppliedState.APPLIED)
    }

    @Test
    fun `a feature that needs no restart never waits for one`() {
        val ctx = JournalContext(restartRequired = setOf("other"), modemStartedMs = 1L)

        assertThat(JournalFold.liveRows(listOf(journalRecord(1)), ctx).single().state).isEqualTo(AppliedState.APPLIED)
    }

    @Test
    fun `a research write is no live change`() {
        assertThat(JournalFold.liveRows(listOf(journalRecord(1, trigger = "research")), none)).isEmpty()
    }

    @Test
    fun `the device slot reads as all SIMs and each SIM has its own row`() {
        val device = journalRecord(1, feature = "hook_mode", sim = SimSlot.DEVICE)
        val sim0 = journalRecord(2, sim = SimSlot(0))
        val sim1 = journalRecord(3, sim = SimSlot(1))

        val rows = JournalFold.liveRows(listOf(device, sim0, sim1), none)

        assertThat(rows.map { it.featureId to it.sim?.index }).containsExactly(
            "hook_mode" to null,
            "block_2g" to 0,
            "block_2g" to 1,
        )
    }

    @Test
    fun `rows come newest first and never more than the cap`() {
        val many = (1L..600L).map { journalRecord(it, feature = "f$it") }

        val rows = JournalFold.liveRows(many, none)

        assertThat(rows).hasSize(500)
        assertThat(rows.first().sinceMs).isEqualTo(600_000L)
        assertThat(rows.zipWithNext().all { (a, b) -> a.sinceMs >= b.sinceMs }).isTrue()
    }

    @Test
    fun `restorable count leaves out failed changes`() {
        val rows = JournalFold.liveRows(
            listOf(journalRecord(1), journalRecord(2, feature = "b", state = JournalState.FAILED, abortReason = "x")),
            none,
        )

        assertThat(JournalFold.revertibleCount(rows)).isEqualTo(1)
    }

    @Test
    fun `an entry carries the values, the source and the read-back`() {
        val record = journalRecord(1, trigger = "rule:Office", prev = "0a", next = "0b")

        val entry = JournalFold.entries(listOf(record), none).single()

        assertThat(entry.fromValue).isEqualTo("0a")
        assertThat(entry.toValue).isEqualTo("0b")
        assertThat(entry.source).isEqualTo(ChangeSource.RULE)
        assertThat(entry.sourceDetail).isEqualTo("Office")
        assertThat(entry.outcome).isEqualTo(ChangeOutcome.READ_BACK)
        assertThat(entry.readbackMs).isEqualTo(1_500L)
        assertThat(entry.atMs).isEqualTo(1_000L)
    }

    @Test
    fun `an old value that was not saved is null and a missing old item reads absent`() {
        val unknown = journalRecord(1, prev = null)
        val missing = journalRecord(2, feature = "b", prevAbsent = true)

        val entries = JournalFold.entries(listOf(unknown, missing), none).associateBy { it.featureId }

        assertThat(entries.getValue("block_2g").fromValue).isNull()
        assertThat(entries.getValue("b").fromValue).isEqualTo("absent")
    }

    @Test
    fun `a change that removes the item reads absent as the new value`() {
        val entry = JournalFold.entries(listOf(journalRecord(1, next = null, readback = null)), none).single()

        assertThat(entry.toValue).isEqualTo("absent")
    }

    @Test
    fun `an aborted change for a call is held and any other abort is failed`() {
        val call = journalRecord(1, state = JournalState.ABORTED, abortReason = CallContext.NO_CHANGE_DURING_CALL)
        val other = journalRecord(2, state = JournalState.ABORTED, abortReason = "not_permitted")

        val entries = JournalFold.entries(listOf(call, other), none)

        assertThat(entries[1].outcome).isEqualTo(ChangeOutcome.HELD)
        assertThat(entries[1].heldReason).isEqualTo(HeldReason.CALL_ACTIVE)
        assertThat(entries[0].outcome).isEqualTo(ChangeOutcome.FAILED)
        assertThat(entries[0].failureReason).isEqualTo("not_permitted")
    }

    @Test
    fun `a change in flight is no entry unless a call is active`() {
        val begun = journalRecord(1, state = JournalState.BEGUN)

        assertThat(JournalFold.entries(listOf(begun), none)).isEmpty()
        assertThat(JournalFold.entries(listOf(begun), JournalContext(callActive = true)).single().outcome)
            .isEqualTo(ChangeOutcome.HELD)
    }

    @Test
    fun `a reverted change still reads as read back in the log`() {
        val entry = JournalFold.entries(listOf(journalRecord(1, state = JournalState.REVERTED)), none).single()

        assertThat(entry.outcome).isEqualTo(ChangeOutcome.READ_BACK)
        assertThat(entry.readbackMs).isEqualTo(1_500L)
    }

    @Test
    fun `entries are newest first and equal times fall back to the higher transaction`() {
        val a = journalRecord(5, begunMs = 7_000L)
        val b = journalRecord(9, feature = "b", begunMs = 7_000L)
        val c = journalRecord(2, feature = "c", begunMs = 9_000L)

        assertThat(JournalFold.entries(listOf(a, b, c), none).map { it.txnId?.value })
            .containsExactly(2L, 9L, 5L).inOrder()
    }

    @Test
    fun `an unsigned transaction number above the signed range sorts as the larger one`() {
        val big = journalRecord(-1L, feature = "big", begunMs = 5_000L)
        val small = journalRecord(3L, feature = "small", begunMs = 5_000L)

        assertThat(JournalFold.entries(listOf(small, big), none).map { it.featureId })
            .containsExactly("big", "small").inOrder()
    }
}
