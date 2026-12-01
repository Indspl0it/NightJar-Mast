package dev.nightjar.mast.store.crypto

import dev.nightjar.mast.store.crypto.StoreKeyException.Reason
import org.junit.After
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutionException
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertNotSame
import kotlin.test.assertTrue

class CachedSecretTest {

    /** A fake Keystore-backed source. It counts reads and fails while [failWith] is set. */
    private class CountingSource : SecretSource {
        val calls = AtomicInteger()

        @Volatile var failWith: Reason? = null

        @Volatile var beforeRead: () -> Unit = {}

        val secret = ByteArray(32) { (it + 3).toByte() }

        override fun read(): ByteArray {
            calls.incrementAndGet()
            beforeRead()
            failWith?.let { throw StoreKeyException(it, "Keystore busy") }
            return secret.copyOf()
        }
    }

    private val source = CountingSource()
    private val cached = CachedSecret(source)
    private val pool = Executors.newFixedThreadPool(2) { r ->
        // A thread that waits for ever must not keep the test JVM alive.
        Thread(r, "cached-secret-test").apply { isDaemon = true }
    }

    @After
    fun stopThreads() {
        pool.shutdownNow()
    }

    @Test
    fun theSourceIsReadOnceAndEveryCallGetsItsOwnCopy() {
        val first = cached.read()
        first.fill(0)
        val second = cached.read()
        assertContentEquals(source.secret, second)
        assertNotSame(first, second)
        assertEquals(1, source.calls.get())
    }

    @Test
    fun aFailedFirstReadAtBootWorksOnTheNextEventWithNoWait() {
        // Boot: the Keystore is busy and the first store open fails.
        source.failWith = Reason.KEYSTORE_UNAVAILABLE
        val error = assertFailsWith<StoreKeyException> { cached.read() }
        assertEquals(Reason.KEYSTORE_UNAVAILABLE, error.reason)

        // The unlock or foreground event comes at once. No clock moves: the read is tried again.
        source.failWith = null
        assertContentEquals(source.secret, cached.read())
        assertEquals(2, source.calls.get())
    }

    @Test
    fun eachCallAfterAFailureTriesOnceAndASuccessIsKept() {
        source.failWith = Reason.IO_ERROR
        repeat(3) { assertFailsWith<StoreKeyException> { cached.read() } }
        assertEquals(3, source.calls.get(), "Each event tries the source once")

        source.failWith = null
        cached.read()
        source.failWith = Reason.IO_ERROR
        // The kept secret is served, the source is not asked again.
        assertContentEquals(source.secret, cached.read())
        assertEquals(4, source.calls.get())
    }

    @Test
    fun aLostSecretKeepsItsReason() {
        source.failWith = Reason.SECRET_INVALID
        val error = assertFailsWith<StoreKeyException> { cached.read() }
        assertEquals(Reason.SECRET_INVALID, error.reason)
    }

    @Test
    fun aCallDuringARunningReadSharesItAndStartsNoSecondKeystoreOperation() {
        val inRead = CountDownLatch(1)
        val release = CountDownLatch(1)
        source.beforeRead = {
            inRead.countDown()
            assertTrue(release.await(WAIT_S, TimeUnit.SECONDS))
        }
        val first = pool.submit<ByteArray> { cached.read() }
        assertTrue(inRead.await(WAIT_S, TimeUnit.SECONDS), "The first read did not start")
        val second = submitAndAwaitParked { cached.read() }
        release.countDown()

        val a = first.get(WAIT_S, TimeUnit.SECONDS)
        val b = second.get(WAIT_S, TimeUnit.SECONDS)
        assertContentEquals(source.secret, a)
        assertContentEquals(source.secret, b)
        assertNotSame(a, b)
        assertEquals(1, source.calls.get())
    }

    @Test
    fun aCallDuringARunningReadThatFailsGetsTheFailureAndTheNextCallTriesAgain() {
        val inRead = CountDownLatch(1)
        val release = CountDownLatch(1)
        source.failWith = Reason.KEYSTORE_UNAVAILABLE
        source.beforeRead = {
            inRead.countDown()
            assertTrue(release.await(WAIT_S, TimeUnit.SECONDS))
        }
        val first = pool.submit<ByteArray> { cached.read() }
        assertTrue(inRead.await(WAIT_S, TimeUnit.SECONDS), "The first read did not start")
        val second = submitAndAwaitParked { cached.read() }
        release.countDown()

        for (call in listOf(first, second)) {
            val error = assertFailsWith<ExecutionException> { call.get(WAIT_S, TimeUnit.SECONDS) }
            val cause = assertIs<StoreKeyException>(error.cause)
            assertEquals(Reason.KEYSTORE_UNAVAILABLE, cause.reason)
        }
        assertEquals(1, source.calls.get())

        source.beforeRead = {}
        source.failWith = null
        assertContentEquals(source.secret, cached.read())
        assertEquals(2, source.calls.get())
    }

    @Test
    fun aReadThatAsksForItsOwnSecretDoesNotWaitForItself() {
        val nested = AtomicInteger()
        source.beforeRead = {
            if (nested.getAndIncrement() == 0) cached.read()
        }
        val call = pool.submit<ByteArray> { cached.read() }
        assertContentEquals(source.secret, call.get(WAIT_S, TimeUnit.SECONDS))
        assertEquals(2, source.calls.get())
    }

    /**
     * Runs [block] on the pool and returns once its thread is parked, that is, once the call waits
     * for the read that already runs. Test code only: it checks the thread state in a short loop.
     */
    private fun submitAndAwaitParked(block: () -> ByteArray): Future<ByteArray> {
        val thread = AtomicReference<Thread>()
        val future = pool.submit<ByteArray> {
            thread.set(Thread.currentThread())
            block()
        }
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(WAIT_S)
        while (true) {
            val state = thread.get()?.state
            if (state == Thread.State.WAITING || state == Thread.State.TIMED_WAITING) return future
            check(System.nanoTime() < deadline) { "The second call did not wait for the running read" }
            Thread.sleep(1)
        }
    }

    private companion object {
        const val WAIT_S = 10L
    }
}
