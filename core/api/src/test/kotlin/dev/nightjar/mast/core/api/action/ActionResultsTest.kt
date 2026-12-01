package dev.nightjar.mast.core.api.action

import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.dal.api.plugin.ControlResult
import dev.nightjar.mast.dal.api.plugin.RefuseReason
import dev.nightjar.mast.dal.api.plugin.SimSlot
import org.junit.Test
import kotlin.test.assertFailsWith

class ActionResultsTest {

    private val target = Target("block_2g", SimSlot(0))
    private val plan = Plan(target, previousValue = "off", previousAbsent = false, newValue = "on", mechanism = "setting")

    @Test
    fun applyResultMapsEveryControlResult() {
        assertThat(ApplyResult.of(ControlResult.Done(byteArrayOf(0x00, 0x0f, 0x7f, 0x80.toByte(), 0xff.toByte()))))
            .isEqualTo(ApplyResult.Applied("000f7f80ff"))
        assertThat(ApplyResult.of(ControlResult.Done(null))).isEqualTo(ApplyResult.Applied(null))
        assertThat(ApplyResult.of(ControlResult.Done(ByteArray(0)))).isEqualTo(ApplyResult.Applied(""))
        assertThat(ApplyResult.of(ControlResult.Failed("timeout"))).isEqualTo(ApplyResult.Failed("timeout"))
        assertThat(ApplyResult.of(ControlResult.Unsupported)).isEqualTo(ApplyResult.Unsupported)
    }

    @Test
    fun revertResultMapsEveryControlResult() {
        assertThat(RevertResult.of(ControlResult.Done(byteArrayOf(0x01)))).isEqualTo(RevertResult.Reverted("01"))
        assertThat(RevertResult.of(ControlResult.Done(null))).isEqualTo(RevertResult.Reverted(null))
        assertThat(RevertResult.of(ControlResult.Refused(RefuseReason.NO_TXN, "no transaction")))
            .isEqualTo(RevertResult.Refused(RefuseReason.NO_TXN, "no transaction"))
        assertThat(RevertResult.of(ControlResult.Failed("io"))).isEqualTo(RevertResult.Failed("io"))
        assertThat(RevertResult.of(ControlResult.Unsupported)).isEqualTo(RevertResult.Unsupported)
    }

    @Test
    fun readBackMustBeLowerCaseHexBytes() {
        assertFailsWith<IllegalArgumentException> { ApplyResult.Applied("ABCD") }
        assertFailsWith<IllegalArgumentException> { ApplyResult.Applied("abc") }
        assertFailsWith<IllegalArgumentException> { RevertResult.Reverted("zz") }
        assertThat(RevertResult.Reverted("").readBack).isEmpty()
    }

    @Test
    fun verifyComparesReadBackWithTheNewValue() {
        val on = ActualState(target, "on")
        val off = ActualState(target, "off")
        val absent = ActualState(target, null, absent = true)

        assertThat(VerifyResult.of(plan, on)).isEqualTo(VerifyResult.Verified(on))
        assertThat(VerifyResult.of(plan, off)).isEqualTo(VerifyResult.Mismatch("on", off))
        assertThat(VerifyResult.of(plan, absent)).isEqualTo(VerifyResult.Mismatch("on", absent))
        assertThat(VerifyResult.of(plan, ActualState.unknown(target))).isInstanceOf(VerifyResult.Unknown::class.java)
    }

    @Test
    fun verifyRejectsAReadBackOfAnotherTarget() {
        assertFailsWith<IllegalArgumentException> {
            VerifyResult.of(plan, ActualState(Target("block_2g", SimSlot(1)), "on"))
        }
    }

    @Test
    fun preflightResultsAreDistinct() {
        val results: List<PreflightResult> = listOf(
            PreflightResult.Ready,
            PreflightResult.Refused(RefuseReason.NOT_AVAILABLE, "no backup"),
            PreflightResult.Unsupported,
        )

        assertThat(results.toSet()).hasSize(3)
    }
}
