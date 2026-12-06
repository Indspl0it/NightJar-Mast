package dev.nightjar.mast.correlation.incident

import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.core.api.model.detection.Incident
import dev.nightjar.mast.core.api.model.detection.Verdict
import dev.nightjar.mast.core.api.store.IncidentStore
import dev.nightjar.mast.correlation.group.CloseReason
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.onSubscription
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.Test
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * Two-thread tests of the incident manager locks. Each one hangs (and times out) or fails on the
 * old manager, which stored and emitted under its state lock and published the status without
 * ordering.
 */
class IncidentManagerConcurrencyTest {
    private val store = MemoryIncidentStore()
    private val clock = TestWallClock()

    @Test(timeout = TEST_TIMEOUT_MS)
    fun aStuckSubscriberHoldsNeitherTheStateLockNorOtherFindings() = runBlocking {
        val manager = IncidentManager(store, testSelector, testClassify, clock)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val release = CompletableDeferred<Unit>()
        val received = AtomicInteger()
        try {
            // A subscriber that stops at its first event, as a slow alert pipeline does.
            val subscribed = CompletableDeferred<Unit>()
            scope.launch {
                manager.events()
                    .onSubscription { subscribed.complete(Unit) }
                    .collect {
                        received.incrementAndGet()
                        release.await()
                    }
            }
            subscribed.await()
            manager.onGroup(attackGroup(1))
            waitFor { received.get() == 1 }

            // The shared buffer takes the next events; the one after them must wait.
            val total = IncidentManager.EVENT_BUFFER + 2
            val producer = scope.launch {
                for (i in 2..total) manager.onGroup(attackGroup(i))
            }
            waitFor { store.all.size >= total }

            // Old manager: the waiting emit holds the state lock, so this read never returns.
            val tracked = withTimeout(LOCK_WAIT_MS) { manager.trackedIncidents() }
            assertThat(tracked).hasSize(total)

            // A finding on another thread is processed and stored while the subscriber is stuck.
            withTimeout(LOCK_WAIT_MS) { withContext(Dispatchers.Default) { manager.onGroup(attackGroup(total + 1)) } }
            assertThat(store.all).hasSize(total + 1)
            assertThat(withTimeout(LOCK_WAIT_MS) { manager.refreshStatus() }.verdict)
                .isEqualTo(StatusVerdict.LIKELY_ATTACK)

            // Every event still arrives, in order, once the subscriber goes on.
            release.complete(Unit)
            withTimeout(LOCK_WAIT_MS) { producer.join() }
            waitFor { received.get() == total + 1 }
        } finally {
            release.complete(Unit)
            scope.cancel()
        }
    }

    @Test(timeout = TEST_TIMEOUT_MS)
    fun anOlderSlowerStatusReadNeverReplacesANewerOne() = runBlocking {
        // A closed Threat that the user did not review, from an earlier run.
        val earlier = IncidentManager(store, testSelector, testClassify, clock)
        earlier.onGroup(group(1, listOf(nullCipher(2), redirect(2))))
        earlier.onGroup(group(1, listOf(nullCipher(2), redirect(2)), closed = CloseReason.IDLE))
        val id = store.all.single().id
        assertThat(store.all.single().verdict).isEqualTo(Verdict.LIKELY_ATTACK)
        clock.now = at(60)

        val gated = FirstListWaits(store)
        val manager = IncidentManager(gated, testSelector, testClassify, clock)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            // Thread A reads the store before the review and stops before it computes.
            val slow = scope.async { manager.refreshStatus() }
            withTimeout(LOCK_WAIT_MS) { gated.entered.await() }

            // The user reviews the incident; thread B computes the status from the newer data.
            store.markReviewed(id)
            assertThat(withTimeout(LOCK_WAIT_MS) { manager.refreshStatus() }.verdict).isEqualTo(StatusVerdict.ALL_CLEAR)

            // Thread A goes on with its older read. Old manager: the status went back to Threat.
            gated.release.complete(Unit)
            withTimeout(LOCK_WAIT_MS) { slow.await() }
            assertThat(manager.status.value.verdict).isEqualTo(StatusVerdict.ALL_CLEAR)
            assertThat(manager.nextStatusChangeInMs()).isNull()
        } finally {
            gated.release.complete(Unit)
            scope.cancel()
        }
    }

    /** One attack group on its own cluster, so each call opens a new incident. */
    private fun attackGroup(index: Int) =
        group(index.toLong(), listOf(nullCipher(2), redirect(2)), cluster = "lte:001-01:${CLUSTER_BASE + index}")

    private suspend fun waitFor(condition: () -> Boolean) {
        withTimeout(LOCK_WAIT_MS) {
            while (!condition()) delay(POLL_MS)
        }
    }

    /**
     * A store whose first list call (of any kind that the status read can use) reads, then waits
     * for [release] before it returns.
     */
    private class FirstListWaits(private val delegate: IncidentStore) : IncidentStore by delegate {
        private val first = AtomicBoolean(true)
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()

        private suspend fun gate(rows: List<Incident>): List<Incident> {
            if (first.compareAndSet(true, false)) {
                entered.complete(Unit)
                release.await()
            }
            return rows
        }

        override suspend fun list(fromMs: Long, toMs: Long, limit: Int): List<Incident> =
            gate(delegate.list(fromMs, toMs, limit))

        override suspend fun listSummaries(fromMs: Long, toMs: Long, limit: Int): List<Incident> =
            gate(delegate.listSummaries(fromMs, toMs, limit))

        override suspend fun listAlerts(fromMs: Long, toMs: Long, limit: Int): List<Incident> =
            gate(delegate.listAlerts(fromMs, toMs, limit))

        override suspend fun listAlertSummaries(fromMs: Long, toMs: Long, limit: Int): List<Incident> =
            gate(delegate.listAlertSummaries(fromMs, toMs, limit))
    }

    private companion object {
        const val TEST_TIMEOUT_MS = 30_000L
        const val LOCK_WAIT_MS = 5_000L
        const val POLL_MS = 5L
        const val CLUSTER_BASE = 1_000
    }
}
