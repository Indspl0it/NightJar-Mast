package dev.nightjar.mast.store.recovery

import androidx.sqlite.db.SupportSQLiteDatabase
import dev.nightjar.mast.store.api.StoreHealth
import dev.nightjar.mast.store.api.fake.FakeBatchingWriter
import dev.nightjar.mast.store.crypto.DatabaseCorruptException
import dev.nightjar.mast.store.crypto.StoreKeyException
import dev.nightjar.mast.store.crypto.StoreKeyUnavailableException
import dev.nightjar.mast.store.db.StoreHealthMonitor
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** A store key error must never start a recovery that moves the healthy database aside. */
@OptIn(ExperimentalCoroutinesApi::class)
class StoreRecoveryWatcherTest {

    // The watcher runs in backgroundScope. advanceUntilIdle() does not wait for background work, so
    // the tests use runCurrent(), which runs every task that is due, background tasks included.

    @get:Rule
    val folder = TemporaryFolder()

    /** Counts recovery attempts. Each one stops at the close step (the database is in use). */
    private inner class CountingHost : RecoveryHost {
        var closes = 0
        override val databaseFile: File get() = File(folder.root, "nightjar.db")
        override suspend fun close(): Boolean {
            closes++
            return false
        }
        override suspend fun open(): SupportSQLiteDatabase = error("not reached")
        override suspend fun refresh() = Unit
    }

    private val monitor = StoreHealthMonitor()
    private val host = CountingHost()

    private fun recovery(dispatcher: kotlinx.coroutines.CoroutineDispatcher) = StoreRecovery(
        host = host,
        opener = object : SalvageOpener {
            override fun <T> read(file: File, block: (SupportSQLiteDatabase) -> T): T = error("not reached")
        },
        writer = FakeBatchingWriter(),
        health = monitor,
        replay = null,
        rescore = null,
        dispatcher = dispatcher,
    )

    @Test
    fun keyErrorsReportCorruptButStartNoRecovery() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        StoreRecoveryWatcher(monitor, recovery(dispatcher)).start(backgroundScope)
        runCurrent()

        val lost = StoreKeyException(StoreKeyException.Reason.SECRET_INVALID, "The wrapped database-key failed authentication")
        monitor.report(StoreHealth.State.CORRUPT, lost)
        monitor.report(StoreHealth.State.CORRUPT, StoreKeyUnavailableException(lost))
        runCurrent()

        assertEquals(StoreHealth.State.CORRUPT, monitor.state.value, "The user still sees the lost key")
        assertFalse(monitor.databaseCorrupt.value)
        assertEquals(0, host.closes)
    }

    @Test
    fun aCorruptFileStartsARecovery() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        StoreRecoveryWatcher(monitor, recovery(dispatcher)).start(backgroundScope)
        runCurrent()

        monitor.report(StoreHealth.State.CORRUPT, DatabaseCorruptException(null))
        runCurrent()

        assertTrue(monitor.databaseCorrupt.value)
        assertEquals(1, host.closes)
    }

    @Test
    fun aPendingRecoveryRunsAtStartUnlessTheCallerRanIt() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val recovery = recovery(dispatcher)
        assertTrue(recovery.pendingMarker.createNewFile())

        StoreRecoveryWatcher(monitor, recovery).start(backgroundScope, runPending = false)
        runCurrent()
        assertEquals(0, host.closes)

        StoreRecoveryWatcher(monitor, recovery).start(backgroundScope)
        runCurrent()
        assertEquals(1, host.closes)
    }

    @Test
    fun theCorruptFlagFollowsTheReports() {
        assertFalse(monitor.databaseCorrupt.value)
        monitor.report(StoreHealth.State.CORRUPT, null)
        assertFalse(monitor.databaseCorrupt.value, "An unknown cause is not a corrupt file")
        monitor.report(StoreHealth.State.CORRUPT, IllegalStateException("file is not a database"))
        assertTrue(monitor.databaseCorrupt.value)
        monitor.report(StoreHealth.State.RECOVERING, null)
        assertTrue(monitor.databaseCorrupt.value)
        monitor.report(StoreHealth.State.OPEN, null)
        assertFalse(monitor.databaseCorrupt.value)
    }
}
