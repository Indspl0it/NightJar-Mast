package dev.nightjar.mast.enforcement.runtime

import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.core.api.fakes.service.FakeCallContext
import dev.nightjar.mast.core.api.service.control.CallActivity
import dev.nightjar.mast.core.api.service.control.CallContext
import kotlinx.coroutines.test.runTest
import org.junit.Test

class CallRuleTest {
    @Test
    fun `a request during a call is skipped and writes and journals nothing`() = runTest {
        for (activity in listOf(CallActivity.CALL, CallActivity.EMERGENCY_CALL)) {
            val calls = FakeCallContext(activity)
            val rig = Rig(callContext = calls)
            val device = FakeDevice()
            val action = FakeAction(device)

            val outcome = rig.runtime.execute(action.request())

            assertThat(outcome).isEqualTo(TransactionOutcome.NotStarted(CallContext.NO_CHANGE_DURING_CALL))
            assertThat(action.calls).isEmpty()
            assertThat(device.value).isEqualTo(Values.PREV)
            assertThat(rig.journal.persisted).isEmpty()
        }
    }

    @Test
    fun `a user request is skipped too and the same request runs once the call has ended`() = runTest {
        val calls = FakeCallContext(CallActivity.CALL)
        val rig = Rig(callContext = calls)
        val device = FakeDevice()
        val action = FakeAction(device)

        val during = rig.runtime.execute(action.request(trigger = "user"))
        calls.set(CallActivity.IDLE)
        val after = rig.runtime.execute(action.request(trigger = "user"))

        assertThat(during).isInstanceOf(TransactionOutcome.NotStarted::class.java)
        assertThat(after).isInstanceOf(TransactionOutcome.Committed::class.java)
        assertThat(device.value).isEqualTo(Values.NEW)
    }
}
