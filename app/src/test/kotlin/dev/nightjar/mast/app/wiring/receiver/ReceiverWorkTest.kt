package dev.nightjar.mast.app.wiring.receiver

import com.google.common.truth.Truth.assertThat
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.isActive
import org.junit.Test

class ReceiverWorkTest {

    /**
     * Two threads: the work waits on a worker thread; the broadcast must stay open (no finish)
     * until the work ends. The old receivers returned at once and Android could freeze the process
     * before the binder call ran.
     */
    @Test
    fun theBroadcastFinishesOnceAfterTheWorkEnds() {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val release = CompletableDeferred<Unit>()
        val inWork = CountDownLatch(1)
        val finished = CountDownLatch(1)
        val finishes = AtomicInteger()
        launchReceiverWork(scope, TAG, "a test", finish = {
            finishes.incrementAndGet()
            finished.countDown()
        }) {
            inWork.countDown()
            release.await()
        }
        assertThat(inWork.await(LATCH_SECONDS, TimeUnit.SECONDS)).isTrue()
        assertThat(finishes.get()).isEqualTo(0)
        release.complete(Unit)
        assertThat(finished.await(LATCH_SECONDS, TimeUnit.SECONDS)).isTrue()
        assertThat(finishes.get()).isEqualTo(1)
        scope.cancel()
    }

    @Test
    fun aFailingWorkFinishesAndLeavesTheScopeRunning() {
        val job = SupervisorJob()
        val scope = CoroutineScope(job + Dispatchers.Default)
        val finished = CountDownLatch(1)
        launchReceiverWork(scope, TAG, "a test", finish = { finished.countDown() }) { error("binder") }
        assertThat(finished.await(LATCH_SECONDS, TimeUnit.SECONDS)).isTrue()
        assertThat(scope.isActive).isTrue()
        job.cancel()
    }

    @Test
    fun anEndedScopeStillFinishesTheBroadcast() {
        val scope = CoroutineScope(Job().apply { cancel() } + Dispatchers.Default)
        val finished = CountDownLatch(1)
        val ran = AtomicInteger()
        launchReceiverWork(scope, TAG, "a test", finish = { finished.countDown() }) { ran.incrementAndGet() }
        assertThat(finished.await(LATCH_SECONDS, TimeUnit.SECONDS)).isTrue()
        assertThat(ran.get()).isEqualTo(0)
    }

    private companion object {
        const val TAG = "NjReceiverWorkTest"
        const val LATCH_SECONDS = 10L
    }
}
