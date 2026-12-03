package dev.nightjar.mast.store.repo

import androidx.room.withTransaction
import androidx.sqlite.db.framework.FrameworkSQLiteOpenHelperFactory
import dev.nightjar.mast.store.crypto.StoreKeys
import dev.nightjar.mast.store.db.NightJarDatabase
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * A read of the incident store does not wait for an open write transaction. The test holds a write
 * transaction open on one thread and reads on another. A read that took the transaction itself would
 * wait for the first and time out here. It needs a store file (WAL gives the reader its own
 * connection), so it does not use the in-memory database.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class RoomIncidentStoreReadIsolationTest {
    private val context = RuntimeEnvironment.getApplication()
    private lateinit var file: File
    private lateinit var db: NightJarDatabase
    private lateinit var store: RoomIncidentStore

    @Before
    fun setUp() {
        file = context.getDatabasePath(StoreKeys.DATABASE_NAME)
        file.parentFile?.mkdirs()
        file.delete()
        db = NightJarDatabase.build(context, FrameworkSQLiteOpenHelperFactory())
        store = RoomIncidentStore(db, FixedRepoClock(), MapJournalStore())
    }

    @After
    fun tearDown() {
        db.close()
        file.delete()
    }

    @Test(timeout = 60_000)
    fun readsRunBesideAnOpenWriteTransaction() {
        val id = runBlocking { store.upsert(incident(signals = listOf(finding()))) }
        val inTransaction = CountDownLatch(1)
        val release = CountDownLatch(1)
        val holder = thread(name = "write-transaction") {
            runBlocking {
                db.withTransaction {
                    inTransaction.countDown()
                    release.await(30, TimeUnit.SECONDS)
                }
            }
        }
        try {
            assertTrue(inTransaction.await(20, TimeUnit.SECONDS), "The write transaction did not start.")

            val got = runBlocking { withTimeoutOrNull(READ_WAIT_MS) { store.get(id) } }
            val listed = runBlocking {
                withTimeoutOrNull(READ_WAIT_MS) { store.list(0L, FixedRepoClock.WALL_MS, limit = 10) }
            }
            val summaries = runBlocking {
                withTimeoutOrNull(READ_WAIT_MS) { store.listSummaries(0L, FixedRepoClock.WALL_MS, limit = 10) }
            }

            assertEquals(id, got?.id, "get waited for the open write transaction")
            assertEquals(listOf(id), listed?.map { it.id }, "list waited for the open write transaction")
            assertEquals(listOf(id), summaries?.map { it.id }, "listSummaries waited for the open write transaction")
        } finally {
            release.countDown()
            holder.join(TimeUnit.SECONDS.toMillis(30))
        }
    }

    private companion object {
        const val READ_WAIT_MS = 10_000L
    }
}
