package dev.nightjar.mast.core.api.action

import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.dal.api.plugin.ControlResult
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.Test
import kotlin.coroutines.cancellation.CancellationException
import kotlin.test.assertFailsWith
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

@OptIn(ExperimentalCoroutinesApi::class)
class GuardedCallsTest {

    @Test
    fun answerWithinTimeoutMapsTheProviderResult() = runTest {
        assertThat(guardedApply(5.seconds) { ControlResult.Done(byteArrayOf(0x01)) })
            .isEqualTo(ApplyResult.Applied("01"))
        assertThat(guardedApply(5.seconds) { ControlResult.Failed("io") }).isEqualTo(ApplyResult.Failed("io"))
        assertThat(guardedRevert(5.seconds) { ControlResult.Done(null) }).isEqualTo(RevertResult.Reverted(null))
    }

    @Test
    fun noAnswerWithinTimeoutIsUncertain() = runTest {
        val apply = guardedApply(1.seconds) {
            delay(10.seconds)
            ControlResult.Done(null)
        }
        val revert = guardedRevert(1.seconds) {
            delay(10.seconds)
            ControlResult.Done(null)
        }

        assertThat(apply).isInstanceOf(ApplyResult.Uncertain::class.java)
        assertThat(revert).isInstanceOf(RevertResult.Uncertain::class.java)
    }

    @Test
    fun exceptionFromTheWriteIsUncertainNotFailed() = runTest {
        assertThat(guardedApply(1.seconds) { throw IllegalStateException("socket closed") })
            .isInstanceOf(ApplyResult.Uncertain::class.java)
        assertThat(guardedApply(1.seconds) { throw CancellationException("peer cancelled") })
            .isInstanceOf(ApplyResult.Uncertain::class.java)
        assertThat(guardedRevert(1.seconds) { throw IllegalStateException("socket closed") })
            .isInstanceOf(RevertResult.Uncertain::class.java)
    }

    @Test
    fun cancelledCallerDoesNotStopAWriteHalfWay() = runTest {
        var finished = false
        val caller = launch {
            guardedApply(5.seconds) {
                delay(1.seconds)
                finished = true
                ControlResult.Done(null)
            }
        }

        advanceTimeBy(500.milliseconds)
        caller.cancel()
        advanceUntilIdle()

        assertThat(finished).isTrue()
        assertThat(caller.isCancelled).isTrue()
    }

    @Test
    fun timeoutMustBePositiveAndFinite() = runTest {
        assertFailsWith<IllegalArgumentException> { guardedApply(Duration.ZERO) { ControlResult.Done(null) } }
        assertFailsWith<IllegalArgumentException> { guardedApply((-1).seconds) { ControlResult.Done(null) } }
        assertFailsWith<IllegalArgumentException> { guardedRevert(Duration.INFINITE) { ControlResult.Done(null) } }
    }
}
