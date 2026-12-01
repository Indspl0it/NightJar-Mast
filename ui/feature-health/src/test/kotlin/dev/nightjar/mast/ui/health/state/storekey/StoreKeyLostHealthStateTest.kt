package dev.nightjar.mast.ui.health.state.storekey

import com.google.common.truth.Truth.assertThat
import java.util.Optional
import java.util.concurrent.CountDownLatch
import java.util.concurrent.CyclicBarrier
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import javax.inject.Singleton
import kotlin.concurrent.thread
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class StoreKeyLostHealthStateTest {

    private class FakeStartFresh(lost: Boolean = true) : StoreStartFresh {
        val lostFlow = MutableStateFlow(lost)
        override val keyLost: Flow<Boolean> = lostFlow
        var calls = 0
        var gate: CompletableDeferred<StartFreshOutcome>? = null
        var outcome: StartFreshOutcome = StartFreshOutcome.RESTARTING
        var error: Exception? = null

        override suspend fun startFresh(): StartFreshOutcome {
            calls++
            error?.let { throw it }
            return gate?.await() ?: outcome
        }
    }

    private fun TestScope.provider(source: StoreStartFresh?) =
        StoreKeyLostHealthBannerProvider(source, CoroutineScope(StandardTestDispatcher(testScheduler)))

    @Test
    fun theBannerShowsOnlyWhileTheKeyIsLost() = runTest {
        val source = FakeStartFresh(lost = true)
        val banner = provider(source)
        assertThat(banner.visible.first()).isTrue()
        source.lostFlow.value = false
        assertThat(banner.visible.first()).isFalse()
    }

    @Test
    fun withoutASourceOrWithAFailingSourceTheBannerHides() = runTest {
        assertThat(provider(null).visible.first()).isFalse()
        val failing = object : StoreStartFresh {
            override val keyLost: Flow<Boolean> = flow { throw IllegalStateException("no store") }
            override suspend fun startFresh() = StartFreshOutcome.FAILED
        }
        assertThat(provider(failing).visible.first()).isFalse()
    }

    @Test
    fun aSecondTapWhileTheRemovalRunsDoesNothing() = runTest {
        val source = FakeStartFresh().apply { gate = CompletableDeferred() }
        val banner = provider(source)

        banner.startFresh()
        advanceUntilIdle()
        banner.startFresh()
        advanceUntilIdle()

        assertThat(source.calls).isEqualTo(1)
        assertThat(banner.step.value).isEqualTo(StartFreshStep.RUNNING)
        source.gate?.complete(StartFreshOutcome.RESTARTING)
        advanceUntilIdle()
        assertThat(banner.step.value).isEqualTo(StartFreshStep.RUNNING)
    }

    @Test
    fun aRefusedAuthenticationOrAFailureOffersTheActionAgain() = runTest {
        val source = FakeStartFresh().apply { outcome = StartFreshOutcome.NOT_AUTHORIZED }
        val banner = provider(source)

        banner.startFresh()
        advanceUntilIdle()
        assertThat(banner.step.value).isEqualTo(StartFreshStep.NOT_AUTHORIZED)

        source.error = IllegalStateException("disk")
        banner.startFresh()
        advanceUntilIdle()
        assertThat(banner.step.value).isEqualTo(StartFreshStep.FAILED)
        assertThat(source.calls).isEqualTo(2)
    }

    /**
     * Two taps on two threads meet at a barrier and call "Start fresh" at the same moment, many
     * times. The old check-then-set let both taps through, so the removal started twice.
     */
    @Test(timeout = 60_000)
    fun twoTapsOnTwoThreadsStartOneRemoval() {
        repeat(RACE_ROUNDS) {
            val calls = AtomicInteger()
            val source = object : StoreStartFresh {
                override val keyLost: Flow<Boolean> = MutableStateFlow(true)
                override suspend fun startFresh(): StartFreshOutcome {
                    calls.incrementAndGet()
                    awaitCancellation()
                }
            }
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
            val banner = StoreKeyLostHealthBannerProvider(source, scope)
            val barrier = CyclicBarrier(2)
            val done = CountDownLatch(2)
            repeat(2) {
                thread {
                    barrier.await()
                    banner.startFresh()
                    done.countDown()
                }
            }
            assertThat(done.await(10, TimeUnit.SECONDS)).isTrue()
            assertThat(calls.get()).isEqualTo(1)
            assertThat(banner.step.value).isEqualTo(StartFreshStep.RUNNING)
            scope.cancel()
        }
    }

    @Test
    fun theModuleKeepsOneProviderPerProcess() {
        val method = StoreKeyLostHealthModule::class.java.getMethod(
            "provider",
            Optional::class.java,
            CoroutineDispatcher::class.java,
        )
        assertThat(method.isAnnotationPresent(Singleton::class.java)).isTrue()
    }

    @Test
    fun everyOutcomeHasAStep() {
        assertThat(StartFreshRules.after(StartFreshOutcome.RESTARTING)).isEqualTo(StartFreshStep.RUNNING)
        assertThat(StartFreshRules.after(StartFreshOutcome.NOT_AUTHORIZED)).isEqualTo(StartFreshStep.NOT_AUTHORIZED)
        assertThat(StartFreshRules.after(StartFreshOutcome.NOT_NEEDED)).isEqualTo(StartFreshStep.READY)
        assertThat(StartFreshRules.after(StartFreshOutcome.BUSY)).isEqualTo(StartFreshStep.READY)
        assertThat(StartFreshRules.after(StartFreshOutcome.FAILED)).isEqualTo(StartFreshStep.FAILED)
    }

    private companion object {
        const val RACE_ROUNDS = 2_000
    }
}
