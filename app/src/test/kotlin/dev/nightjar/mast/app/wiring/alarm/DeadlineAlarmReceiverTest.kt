package dev.nightjar.mast.app.wiring.alarm

import com.google.common.truth.Truth.assertThat
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runInterruptible
import org.junit.Test

class DeadlineAlarmReceiverTest {

    @Test
    fun theActionOfATagGivesTheTagBack() {
        assertThat(AndroidDeadlineAlarm.tagOf(AndroidDeadlineAlarm.actionOf("NjLockdownEnd"))).isEqualTo("NjLockdownEnd")
        assertThat(AndroidDeadlineAlarm.tagOf("dev.nightjar.mast.alarm.")).isNull()
        assertThat(AndroidDeadlineAlarm.tagOf("android.intent.action.BOOT_COMPLETED")).isNull()
        assertThat(AndroidDeadlineAlarm.tagOf(null)).isNull()
    }

    @Test
    fun aTagWithNoHandlerFinishesTheBroadcastAtOnce() {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val finished = AtomicInteger()
        DeadlineAlarmReceiver.runHandler("unknown", emptyMap(), scope) { finished.incrementAndGet() }
        assertThat(finished.get()).isEqualTo(1)
        scope.cancel()
    }

    /**
     * Two threads: the handler runs on a worker thread and waits; the broadcast must stay open
     * until it ends, so Android does not freeze the new process half way.
     */
    @Test
    fun theBroadcastStaysOpenUntilTheHandlerEnds() {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val inHandler = CountDownLatch(1)
        val releaseHandler = CountDownLatch(1)
        val finished = CountDownLatch(1)
        val finishes = AtomicInteger()
        val handler = DeadlineAlarmHandler {
            inHandler.countDown()
            runInterruptible { releaseHandler.await(LATCH_SECONDS, TimeUnit.SECONDS) }
        }
        DeadlineAlarmReceiver.runHandler("end", mapOf("end" to handler), scope) {
            finishes.incrementAndGet()
            finished.countDown()
        }
        assertThat(inHandler.await(LATCH_SECONDS, TimeUnit.SECONDS)).isTrue()
        assertThat(finishes.get()).isEqualTo(0)
        releaseHandler.countDown()
        assertThat(finished.await(LATCH_SECONDS, TimeUnit.SECONDS)).isTrue()
        assertThat(finishes.get()).isEqualTo(1)
        scope.cancel()
    }

    @Test
    fun aFailingHandlerOrAnEndedScopeStillFinishesTheBroadcastOnce() {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val failed = CountDownLatch(1)
        val failing = DeadlineAlarmHandler { throw IllegalStateException("store") }
        DeadlineAlarmReceiver.runHandler("end", mapOf("end" to failing), scope) { failed.countDown() }
        assertThat(failed.await(LATCH_SECONDS, TimeUnit.SECONDS)).isTrue()

        scope.cancel()
        val cancelled = CountDownLatch(1)
        val ran = AtomicInteger()
        DeadlineAlarmReceiver.runHandler("end", mapOf("end" to DeadlineAlarmHandler { ran.incrementAndGet() }), scope) {
            cancelled.countDown()
        }
        assertThat(cancelled.await(LATCH_SECONDS, TimeUnit.SECONDS)).isTrue()
        assertThat(ran.get()).isEqualTo(0)
    }

    @Test
    fun theManifestDeclaresTheReceiverNotExported() {
        val manifest = listOf("src/main/AndroidManifest.xml", "app/src/main/AndroidManifest.xml")
            .map { java.io.File(it) }
            .first { it.isFile }
            .readText()
        val at = manifest.indexOf(".app.wiring.alarm.DeadlineAlarmReceiver")
        assertThat(at).isGreaterThan(0)
        val tag = manifest.substring(at, manifest.indexOf("/>", at))
        assertThat(tag).contains("android:exported=\"false\"")
    }

    private companion object {
        const val LATCH_SECONDS = 10L
    }
}
