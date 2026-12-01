package dev.nightjar.mast.core.api.action

import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.core.api.model.entity.JournalRecord
import dev.nightjar.mast.core.api.model.policy.JournalState
import dev.nightjar.mast.dal.api.plugin.RefuseReason
import dev.nightjar.mast.dal.api.plugin.SimSlot
import dev.nightjar.mast.dal.api.plugin.TxnId
import org.junit.Test
import kotlin.test.assertFailsWith

class SafetyChecksTest {

    private val target = Target("block_2g", SimSlot(0))

    private fun record(
        state: JournalState = JournalState.COMMITTED,
        prevValue: String? = "00",
        prevAbsent: Boolean = false,
        newValue: String? = "01",
    ) = JournalRecord(
        txnId = TxnId(7L),
        featureId = "block_2g",
        actionId = "block_2g",
        mechanism = "setting",
        target = "block_2g",
        sim = SimSlot(0),
        prevValue = prevValue,
        prevAbsent = prevAbsent,
        newValue = newValue,
        state = state,
        trigger = "level",
        abortReason = if (state == JournalState.ABORTED) "stopped" else null,
        begunMs = 1L,
        committedMs = if (state == JournalState.COMMITTED) 2L else null,
        revertedMs = if (state == JournalState.REVERTED) 3L else null,
    )

    // Plan outcome

    @Test
    fun planOutcomeHasThreeArms() {
        val desired = DesiredState(target, "01", "level")

        assertThat(PlanOutcome.of(desired, ActualState(target, "01"), "setting")).isEqualTo(PlanOutcome.NoChange)
        assertThat(PlanOutcome.of(desired, ActualState.unknown(target), "setting")).isEqualTo(PlanOutcome.Unknown)
        assertThat(PlanOutcome.of(desired, ActualState(target, "00"), "setting", risky = true)).isEqualTo(
            PlanOutcome.Change(Plan(target, "00", previousAbsent = false, newValue = "01", mechanism = "setting", risky = true)),
        )
        assertThat(PlanOutcome.of(desired, ActualState(target, null, absent = true), "setting")).isEqualTo(
            PlanOutcome.Change(Plan(target, null, previousAbsent = true, newValue = "01", mechanism = "setting")),
        )
    }

    @Test
    fun planOutcomeRejectsMixedTargetsAndBlankMechanism() {
        val desired = DesiredState(target, "01", "level")

        assertFailsWith<IllegalArgumentException> {
            PlanOutcome.of(desired, ActualState(Target("block_2g", SimSlot(1)), "00"), "setting")
        }
        assertFailsWith<IllegalArgumentException> { PlanOutcome.of(desired, ActualState(target, "00"), "") }
    }

    // Apply and revert result arms

    @Test
    fun uncertainIsItsOwnArm() {
        assertThat(ApplyResult.Uncertain("timeout")).isNotEqualTo(ApplyResult.Failed("timeout"))
        assertThat(RevertResult.Uncertain("timeout")).isNotEqualTo(RevertResult.Failed("timeout"))
    }

    @Test
    fun aRevertRefusalKeepsItsReason() {
        assertThat(RevertResult.Refused(RefuseReason.PREV_MISMATCH, "changed").reason).isEqualTo(RefuseReason.PREV_MISMATCH)
    }

    // Revert precheck

    @Test
    fun revertStartsWhenTheSettingStillHasTheNewValue() {
        assertThat(RevertResult.precheck(record(), ActualState(target, "01"))).isNull()
        assertThat(RevertResult.precheck(record(state = JournalState.FAILED), ActualState(target, "01"))).isNull()
        assertThat(RevertResult.precheck(record(state = JournalState.BEGUN), ActualState(target, "01"))).isNull()
    }

    @Test
    fun revertIsRefusedWhenSomethingElseChangedTheSetting() {
        val result = RevertResult.precheck(record(), ActualState(target, "02"))

        assertThat((result as RevertResult.Refused).reason).isEqualTo(RefuseReason.PREV_MISMATCH)
        assertThat((RevertResult.precheck(record(), ActualState(target, null, absent = true)) as RevertResult.Refused).reason)
            .isEqualTo(RefuseReason.PREV_MISMATCH)
    }

    @Test
    fun revertIsRefusedWhenTheCurrentValueIsNotKnown() {
        val result = RevertResult.precheck(record(), ActualState.unknown(target))

        assertThat((result as RevertResult.Refused).reason).isEqualTo(RefuseReason.NOT_AVAILABLE)
    }

    @Test
    fun nothingToRevertForAbortedRevertedOrAlreadyPrevious() {
        assertThat(RevertResult.precheck(record(state = JournalState.ABORTED), ActualState(target, "01")))
            .isInstanceOf(RevertResult.NothingToRevert::class.java)
        assertThat(RevertResult.precheck(record(state = JournalState.REVERTED), ActualState(target, "01")))
            .isInstanceOf(RevertResult.NothingToRevert::class.java)
        assertThat(RevertResult.precheck(record(), ActualState(target, "00")))
            .isInstanceOf(RevertResult.NothingToRevert::class.java)
    }

    @Test
    fun revertHandlesCreatedAndRemovedItems() {
        val created = record(prevValue = null, prevAbsent = true, newValue = "01")
        val removed = record(prevValue = "00", newValue = null)

        assertThat(RevertResult.precheck(created, ActualState(target, "01"))).isNull()
        assertThat(RevertResult.precheck(created, ActualState(target, null, absent = true)))
            .isInstanceOf(RevertResult.NothingToRevert::class.java)
        assertThat(RevertResult.precheck(removed, ActualState(target, null, absent = true))).isNull()
        assertThat(RevertResult.precheck(removed, ActualState(target, "00")))
            .isInstanceOf(RevertResult.NothingToRevert::class.java)
    }

    // Canonical value form

    @Test
    fun canonicalBytesAreLowerCaseHex() {
        assertThat(CanonicalValue.ofBytes(byteArrayOf(0x00, 0x0a, 0x7f, 0x80.toByte(), 0xff.toByte()))).isEqualTo("000a7f80ff")
        assertThat(CanonicalValue.ofBytes(ByteArray(0))).isEmpty()
        assertThat(CanonicalValue.isHexBytes("000a7f80ff")).isTrue()
        assertThat(CanonicalValue.isHexBytes("")).isTrue()
        assertThat(CanonicalValue.isHexBytes("0A")).isFalse()
        assertThat(CanonicalValue.isHexBytes("abc")).isFalse()
    }
}
