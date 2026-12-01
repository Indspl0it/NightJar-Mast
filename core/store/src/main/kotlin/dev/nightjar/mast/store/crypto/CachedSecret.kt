package dev.nightjar.mast.store.crypto

import java.util.concurrent.CompletableFuture
import java.util.concurrent.ExecutionException

/**
 * One secret, unwrapped at most once per process and shared by every consumer.
 *
 * - The first successful read of [source] is kept in memory for the life of the process. Each
 *   call returns a new copy that the caller owns and may zero.
 * - One read of [source] at a time. A call that arrives while a read runs does not start a second
 *   Keystore operation: it waits for that read and shares its result, the secret or the failure.
 * - A failure is not kept and starts no wait. The next call that arrives when no read runs asks
 *   [source] once more. The callers are real events (the store opens on unlock, app start or
 *   foreground; an identifier is hashed for a new row), so a busy Keystore at boot is asked again
 *   on the next such event, not after a timer.
 * - The lock guards only the state. No Keystore or file operation runs while it is held.
 * - A call from inside the running read on the same thread (the source asks for its own secret)
 *   reads [source] directly instead of waiting for itself.
 */
class CachedSecret(private val source: SecretSource) : SecretSource {

    private val lock = Any()

    // Guarded by lock.
    private var value: ByteArray? = null
    private var inFlight: CompletableFuture<ByteArray>? = null
    private var reader: Thread? = null

    override fun read(): ByteArray {
        val running: CompletableFuture<ByteArray>?
        val pending: CompletableFuture<ByteArray>?
        val nested: Boolean
        synchronized(lock) {
            value?.let { return it.copyOf() }
            running = inFlight
            nested = running != null && reader === Thread.currentThread()
            pending = if (running == null) {
                CompletableFuture<ByteArray>().also {
                    inFlight = it
                    reader = Thread.currentThread()
                }
            } else {
                null
            }
        }
        // Every path below runs without the lock.
        return when {
            pending != null -> readAsLeader(pending)
            nested -> readSourceCopy()
            else -> awaitShared(checkNotNull(running))
        }
    }

    /** Reads [source] for every caller that waits on [pending]. Runs without the lock. */
    private fun readAsLeader(pending: CompletableFuture<ByteArray>): ByteArray {
        val kept = try {
            readSourceCopy()
        } catch (e: Throwable) {
            synchronized(lock) {
                inFlight = null
                reader = null
            }
            pending.completeExceptionally(e)
            throw e
        }
        synchronized(lock) {
            value = kept
            inFlight = null
            reader = null
        }
        pending.complete(kept)
        return kept.copyOf()
    }

    /** One read of [source]. The returned array is a copy; the source array is zeroed. */
    private fun readSourceCopy(): ByteArray {
        val secret = source.read()
        return try {
            secret.copyOf()
        } finally {
            secret.fill(0)
        }
    }

    /**
     * Waits, without the lock, for the read that runs on another thread. Returns a copy of its
     * secret, or throws its failure.
     */
    private fun awaitShared(running: CompletableFuture<ByteArray>): ByteArray = try {
        running.get().copyOf()
    } catch (e: ExecutionException) {
        val cause = e.cause ?: e
        if (cause is StoreKeyException) {
            throw StoreKeyException(cause.reason, "The shared secret read failed.", cause)
        }
        throw cause
    } catch (e: InterruptedException) {
        Thread.currentThread().interrupt()
        throw StoreKeyException(StoreKeyException.Reason.KEYSTORE_UNAVAILABLE, "The wait for the secret was interrupted.", e)
    }
}
