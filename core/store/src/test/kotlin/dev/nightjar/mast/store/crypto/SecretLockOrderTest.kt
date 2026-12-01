package dev.nightjar.mast.store.crypto

import org.junit.After
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutionException
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicBoolean
import javax.crypto.SecretKey
import javax.crypto.spec.SecretKeySpec
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.test.fail

/**
 * The store secrets and the database open never wait for each other.
 *
 * The test copies the lock shape of the app. [openDatabase] stands in for the open helper: it holds
 * the helper lock while it reads the database key, as the keyed open helper does. The hash secret
 * asks the "existing data" check, and that check opens the database, as the store crypto module
 * wires it. On the lab phone, one thread held the secret file lock inside that check and waited for
 * the helper lock, while the Room open held the helper lock and waited for the file lock.
 */
class SecretLockOrderTest {

    @get:Rule
    val folder = TemporaryFolder()

    private val health = RecordingHealthSink()
    private val keyBytes = ByteArray(32) { it.toByte() }
    private val kek = KekProvider { SecretKeySpec(keyBytes, "AES") }

    private val helperLock = Any()
    private val pool: ExecutorService = Executors.newFixedThreadPool(2) { r ->
        // A deadlocked thread must not keep the test JVM alive.
        Thread(r, "secret-lock-order").apply { isDaemon = true }
    }

    private lateinit var databaseFile: File
    private lateinit var storedDatabaseKey: ByteArray

    @After
    fun stopThreads() {
        pool.shutdownNow()
    }

    /** A database file and its wrapped database key exist. The hash secret file is missing. */
    private fun existingStore(databaseKek: KekProvider = kek): CachedSecret {
        val keyFile = File(folder.root, StoreKeys.DATABASE_KEY_FILE)
        storedDatabaseKey = WrappedSecretFile(keyFile, StoreKeys.DATABASE_KEY_PURPOSE, kek, { false }, health).read()
        databaseFile = File(folder.root, StoreKeys.DATABASE_NAME).apply { writeBytes(ByteArray(16)) }
        return CachedSecret(
            WrappedSecretFile(keyFile, StoreKeys.DATABASE_KEY_PURPOSE, databaseKek, { databaseFile.exists() }, health),
        )
    }

    private fun hashSecret(rowsKeyed: () -> Boolean): CachedSecret = CachedSecret(
        LazyFileSecret {
            WrappedSecretFile(
                file = File(folder.root, StoreKeys.HASH_SECRET_FILE),
                purpose = StoreKeys.HASH_SECRET_PURPOSE,
                kek = kek,
                existingData = StoreSecrets.saltedDataCheck({ databaseFile.exists() }, rowsKeyed),
                health = health,
            )
        },
    )

    /** The open helper: the database key is read while the helper lock is held. */
    private fun openDatabase(databaseKey: SecretSource, whileLocked: () -> Unit = {}): ByteArray =
        synchronized(helperLock) {
            whileLocked()
            databaseKey.read()
        }

    private fun <T> Future<T>.within(what: String): T = try {
        get(WAIT_S, TimeUnit.SECONDS)
    } catch (e: TimeoutException) {
        fail("$what did not finish in $WAIT_S s: the threads wait for each other")
    }

    @Test
    fun theDataCheckOfASecretNeverHoldsItsFileLockWhileTheDatabaseOpens() {
        val databaseKey = existingStore()
        val checkRunning = CountDownLatch(1)
        val helperHeld = CountDownLatch(1)
        // Thread A: the identifier hasher reads the missing hash secret. Its data check opens the
        // database only after thread B holds the helper lock.
        val hash = hashSecret {
            checkRunning.countDown()
            helperHeld.await(WAIT_S, TimeUnit.SECONDS)
            openDatabase(databaseKey)
            false
        }
        val hashRead = pool.submit<ByteArray> { hash.read() }
        // Thread B: Room opens the database while thread A is inside the data check.
        val open = pool.submit<ByteArray> {
            assertTrue(checkRunning.await(WAIT_S, TimeUnit.SECONDS), "The data check did not start")
            openDatabase(databaseKey) { helperHeld.countDown() }
        }

        assertContentEquals(storedDatabaseKey, open.within("The database open"))
        assertEquals(StoreKeys.SECRET_BYTES, hashRead.within("The hash secret read").size)
        assertTrue(File(folder.root, StoreKeys.HASH_SECRET_FILE).exists(), "No keyed rows, so the secret is made")
    }

    @Test
    fun aReadOfOneSecretNeverWaitsForTheFileLockOfAnother() {
        val checkRunning = CountDownLatch(1)
        val databaseKeyLocked = CountDownLatch(1)
        val hold = AtomicBoolean(true)
        val checkSeenWhileLocked = AtomicBoolean(false)
        // The database key unwrap asks the key-encryption key under the database key file lock.
        // The first time, it waits there until the hash secret data check runs.
        val databaseKek = object : KekProvider {
            override fun kek(): SecretKey {
                if (hold.getAndSet(false)) {
                    databaseKeyLocked.countDown()
                    checkSeenWhileLocked.set(checkRunning.await(HOLD_S, TimeUnit.SECONDS))
                }
                return SecretKeySpec(keyBytes, "AES")
            }
        }
        val databaseKey = existingStore(databaseKek)
        // Thread B: Room holds the helper lock and is inside the database key file lock.
        val open = pool.submit<ByteArray> { openDatabase(databaseKey) }
        // Thread A: the hash secret read starts now. Its data check needs the helper lock.
        val hash = hashSecret {
            checkRunning.countDown()
            openDatabase(databaseKey)
            false
        }
        val hashRead = pool.submit<ByteArray> {
            assertTrue(databaseKeyLocked.await(WAIT_S, TimeUnit.SECONDS), "The database key read did not start")
            hash.read()
        }

        assertContentEquals(storedDatabaseKey, open.within("The database open"))
        assertEquals(StoreKeys.SECRET_BYTES, hashRead.within("The hash secret read").size)
        assertTrue(
            checkSeenWhileLocked.get(),
            "The hash secret read waited for the database key file lock: the two files share one lock",
        )
    }

    @Test
    fun keyedRowsFoundWithoutTheLockStillRefuseANewSecret() {
        val databaseKey = existingStore()
        val hash = hashSecret {
            openDatabase(databaseKey)
            true
        }
        val error = runCatching { pool.submit<ByteArray> { hash.read() }.within("The hash secret read") }
            .exceptionOrNull()
        val cause = (error as? ExecutionException)?.cause ?: error
        val keyError = assertIs<StoreKeyException>(cause)
        assertEquals(StoreKeyException.Reason.SECRET_MISSING, keyError.reason)
        assertFalse(File(folder.root, StoreKeys.HASH_SECRET_FILE).exists(), "No new secret over keyed rows")
    }

    private companion object {
        const val WAIT_S = 5L
        const val HOLD_S = 2L
    }
}
