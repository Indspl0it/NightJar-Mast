package dev.nightjar.mast.store.db

import app.cash.turbine.test
import dev.nightjar.mast.store.api.StoreHealth.State
import dev.nightjar.mast.store.crypto.StoreKeyException
import dev.nightjar.mast.store.crypto.StoreKeyUnavailableException
import dev.nightjar.mast.store.writer.CommitRecovered
import kotlinx.coroutines.test.runTest
import org.junit.Test
import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class StoreHealthMonitorTest {

    @Test
    fun startsOpen() {
        assertEquals(State.OPEN, StoreHealthMonitor().state.value)
    }

    @Test
    fun reportsChangeTheState() = runTest {
        val monitor = StoreHealthMonitor()
        monitor.state.test {
            assertEquals(State.OPEN, awaitItem())
            monitor.report(State.RECOVERING, IOException("disk full"))
            assertEquals(State.RECOVERING, awaitItem())
            monitor.report(State.OPEN, null)
            assertEquals(State.OPEN, awaitItem())
            monitor.report(State.CORRUPT, IllegalStateException("file is not a database"))
            assertEquals(State.CORRUPT, awaitItem())
            expectNoEvents()
        }
    }

    @Test
    fun aTemporaryFailureDoesNotHideCorruption() {
        val monitor = StoreHealthMonitor()
        monitor.report(State.CORRUPT, null)
        monitor.report(State.RECOVERING, IOException("disk full"))
        assertEquals(State.CORRUPT, monitor.state.value)
    }

    @Test
    fun onlyASuccessfulOpenEndsCorruption() {
        val monitor = StoreHealthMonitor()
        monitor.report(State.CORRUPT, null)
        monitor.report(State.CORRUPT, null)
        assertEquals(State.CORRUPT, monitor.state.value)
        monitor.report(State.OPEN, null)
        assertEquals(State.OPEN, monitor.state.value)
    }

    @Test
    fun repeatedReportsOfTheSameStateEmitOnce() = runTest {
        val monitor = StoreHealthMonitor()
        monitor.state.test {
            assertEquals(State.OPEN, awaitItem())
            monitor.report(State.OPEN, null)
            monitor.report(State.RECOVERING, null)
            monitor.report(State.RECOVERING, null)
            assertEquals(State.RECOVERING, awaitItem())
            expectNoEvents()
        }
    }

    @Test
    fun theTransitionRuleCoversEveryPair() {
        State.entries.forEach { current ->
            State.entries.forEach { reported ->
                val expected = if (current == State.CORRUPT && reported == State.RECOVERING) State.CORRUPT else reported
                assertEquals(expected, StoreHealthMonitor.next(current, reported), "$current then $reported")
            }
        }
    }

    @Test
    fun reportsFromManyThreadsNeverThrowAndCorruptionWins() {
        val monitor = StoreHealthMonitor()
        val threads = 8
        val pool = Executors.newFixedThreadPool(threads)
        val start = CountDownLatch(1)
        val done = CountDownLatch(threads)
        val errors = java.util.concurrent.ConcurrentLinkedQueue<Throwable>()
        try {
            repeat(threads) { worker ->
                pool.execute {
                    try {
                        start.await()
                        repeat(REPORTS_PER_THREAD) {
                            monitor.report(if (worker == 0) State.CORRUPT else State.RECOVERING, null)
                        }
                    } catch (e: Throwable) {
                        errors += e
                    } finally {
                        done.countDown()
                    }
                }
            }
            start.countDown()
            assertTrue(done.await(TIMEOUT_SECONDS, TimeUnit.SECONDS), "workers finished")
        } finally {
            pool.shutdownNow()
        }
        assertTrue(errors.isEmpty(), "no report threw: $errors")
        // Once any CORRUPT report lands, RECOVERING reports cannot replace it.
        assertEquals(State.CORRUPT, monitor.state.value)
    }

    private companion object {
        const val REPORTS_PER_THREAD = 1_000
        const val TIMEOUT_SECONDS = 10L
    }

    @Test
    fun aLostStoreKeyStaysLostAfterARoutineCommitAndADatabaseOpen() {
        val monitor = StoreHealthMonitor()
        val lost = StoreKeyException(StoreKeyException.Reason.SECRET_INVALID, "The Keystore key is unusable")

        monitor.report(State.CORRUPT, lost)

        assertTrue(monitor.storeKeyLost.value)
        assertFalse(monitor.databaseCorrupt.value, "A lost key never starts the file recovery")
        monitor.report(State.RECOVERING, null)
        assertTrue(monitor.storeKeyLost.value)

        // A routine commit after a failure proves only that the database takes writes.
        monitor.report(State.OPEN, CommitRecovered())
        assertTrue(monitor.storeKeyLost.value)
        assertEquals(State.CORRUPT, monitor.state.value, "Health does not read all clear while the key is lost")

        // A database open proves only the database key, not the lost secret.
        monitor.report(State.OPEN, null)
        assertTrue(monitor.storeKeyLost.value)
        assertEquals(State.CORRUPT, monitor.state.value, "The start-fresh notice stays after a database open")
    }

    @Test
    fun atBootALostFileKeyStaysCorruptWhenRoomOpensLater() {
        val monitor = StoreHealthMonitor()
        // A busy Keystore delays the database key.
        monitor.report(State.RECOVERING, StoreKeyException(StoreKeyException.Reason.KEYSTORE_UNAVAILABLE, "busy"))
        // The file key is lost while files keyed with it exist.
        monitor.report(State.CORRUPT, StoreKeyException(StoreKeyException.Reason.SECRET_MISSING, "The file key is missing"))
        // Room opens the database at last.
        monitor.report(State.OPEN, null)

        assertTrue(monitor.storeKeyLost.value)
        assertEquals(State.CORRUPT, monitor.state.value)
    }

    @Test
    fun aRoutineCommitDoesNotEndACorruptFile() {
        val monitor = StoreHealthMonitor()
        monitor.report(State.CORRUPT, IllegalStateException("file is not a database"))
        assertTrue(monitor.databaseCorrupt.value)

        monitor.report(State.OPEN, CommitRecovered())
        assertTrue(monitor.databaseCorrupt.value, "The recovery must still run")
        assertEquals(State.CORRUPT, monitor.state.value)

        // A good open or a finished recovery ends it.
        monitor.report(State.OPEN, null)
        assertFalse(monitor.databaseCorrupt.value)
        assertEquals(State.OPEN, monitor.state.value)
    }

    @Test
    fun aRoutineCommitEndsATemporaryFailureAndACorruptStateWithNoFlag() {
        val monitor = StoreHealthMonitor()
        monitor.report(State.RECOVERING, IOException("disk full"))
        monitor.report(State.OPEN, CommitRecovered())
        assertEquals(State.OPEN, monitor.state.value)

        // A corrupt report with an unknown cause sets no flag, so a working commit ends it.
        monitor.report(State.CORRUPT, null)
        monitor.report(State.OPEN, CommitRecovered())
        assertEquals(State.OPEN, monitor.state.value)
    }

    @Test
    fun aMissingSecretWrappedInTheOpenErrorIsAKeyLoss() {
        val missing = StoreKeyException(StoreKeyException.Reason.SECRET_MISSING, "The secret is missing")
        assertTrue(StoreHealthMonitor.isKeyLoss(StoreKeyUnavailableException(missing)))
    }

    @Test
    fun aBusyKeystoreOrACorruptFileIsNotAKeyLoss() {
        val monitor = StoreHealthMonitor()
        monitor.report(State.CORRUPT, StoreKeyException(StoreKeyException.Reason.KEYSTORE_UNAVAILABLE, "busy"))
        monitor.report(State.CORRUPT, IOException("file is not a database"))
        monitor.report(State.CORRUPT, null)
        assertFalse(monitor.storeKeyLost.value)
    }
}
