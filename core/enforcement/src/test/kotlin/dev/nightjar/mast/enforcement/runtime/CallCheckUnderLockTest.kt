package dev.nightjar.mast.enforcement.runtime

import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.core.api.fakes.service.FakeCallContext
import dev.nightjar.mast.core.api.service.control.CallActivity
import dev.nightjar.mast.core.api.service.control.CallContext
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Test

/**
 * The one call check runs after the setting lock is taken. A request that waited for a busy setting
 * while a call started must not apply when it gets the lock.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class CallCheckUnderLockTest {

    @Test
    fun `a request that waited for the lock while a call started does not apply`() = runTest {
        val calls = FakeCallContext(CallActivity.IDLE)
        val rig = Rig(callContext = calls)
        val action = FakeAction(FakeDevice(Values.PREV))
        val applying = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        action.onApply = { _, _ ->
            if (!applying.isCompleted) {
                applying.complete(Unit)
                release.await()
            }
        }

        // Thread one holds the lock of the setting inside apply.
        val first = async { rig.runtime.execute(action.request(Values.NEW)) }
        applying.await()
        // Thread two asks for the same setting before the call: it waits for the lock.
        val second = async { rig.runtime.execute(action.request(Values.OTHER)) }
        runCurrent()
        assertThat(second.isCompleted).isFalse()

        calls.set(CallActivity.CALL)
        release.complete(Unit)

        assertThat(first.await()).isInstanceOf(TransactionOutcome.Committed::class.java)
        val skipped = second.await()
        assertThat(skipped).isEqualTo(TransactionOutcome.NotStarted(CallContext.NO_CHANGE_DURING_CALL))
        assertThat(action.calls.count { it == "apply" }).isEqualTo(1)
        assertThat(action.device.value).isEqualTo(Values.NEW)
        // The skipped request left no journal row.
        assertThat(rig.journal.persisted).hasSize(1)
    }

    @Test
    fun `a request during a call is still skipped before anything is read`() = runTest {
        val rig = Rig(callContext = FakeCallContext(CallActivity.CALL))
        val action = FakeAction(FakeDevice(Values.PREV))

        val outcome = rig.runtime.execute(action.request())

        assertThat(outcome).isEqualTo(TransactionOutcome.NotStarted(CallContext.NO_CHANGE_DURING_CALL))
        assertThat(action.calls).isEmpty()
        assertThat(rig.journal.persisted).isEmpty()
    }
}
