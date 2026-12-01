package dev.nightjar.mast.policy.reconcile.schedule

import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.core.api.fakes.service.FakeCallContext
import dev.nightjar.mast.core.api.service.control.CallActivity
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class CallEndedTriggerSourceTest {
    private val calls = FakeCallContext()
    private val source = CallEndedTriggerSource(calls)

    private fun kotlinx.coroutines.test.TestScope.collectCauses(into: MutableList<TriggerCause>) =
        launch(UnconfinedTestDispatcher(testScheduler)) { source.triggers().collect { into += it.cause } }

    @Test
    fun theEndOfACallAsksForOnePass() = runTest {
        val causes = mutableListOf<TriggerCause>()
        val job = collectCauses(causes)

        calls.set(CallActivity.CALL)
        assertThat(causes).isEmpty()
        calls.set(CallActivity.IDLE)

        assertThat(causes).containsExactly(TriggerCause.CALL_ENDED)
        job.cancel()
    }

    @Test
    fun eachShortCallGivesItsOwnPass() = runTest {
        val causes = mutableListOf<TriggerCause>()
        val job = collectCauses(causes)

        repeat(2) {
            calls.set(CallActivity.CALL)
            calls.set(CallActivity.IDLE)
        }

        assertThat(causes).containsExactly(TriggerCause.CALL_ENDED, TriggerCause.CALL_ENDED)
        job.cancel()
    }

    @Test
    fun aStartWithNoCallAsksForNothing() = runTest {
        val causes = mutableListOf<TriggerCause>()
        val job = collectCauses(causes)

        assertThat(causes).isEmpty()
        job.cancel()
    }

    @Test
    fun aMoveBetweenACallAndAnEmergencyCallIsNotAnEnd() = runTest {
        val causes = mutableListOf<TriggerCause>()
        val job = collectCauses(causes)

        calls.set(CallActivity.CALL)
        calls.set(CallActivity.EMERGENCY_CALL)
        assertThat(causes).isEmpty()
        calls.set(CallActivity.IDLE)

        assertThat(causes).containsExactly(TriggerCause.CALL_ENDED)
        job.cancel()
    }
}
