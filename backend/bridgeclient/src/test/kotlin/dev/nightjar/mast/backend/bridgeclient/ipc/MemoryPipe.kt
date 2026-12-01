package dev.nightjar.mast.backend.bridgeclient.ipc

import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/**
 * One-way in-memory byte pipe with a fixed buffer, for the fake bridge.
 *
 * A read waits for data. It returns -1 after [closeWriter] when the buffer is empty, and throws
 * after [closeReader]. A write waits for room and throws after either close. Both closes wake
 * every waiting thread at once, like a socket shutdown.
 */
internal class MemoryPipe(capacity: Int = DEFAULT_CAPACITY) {
    private val lock = ReentrantLock()
    private val changed = lock.newCondition()
    private val buffer = ByteArray(capacity)
    private var head = 0
    private var size = 0
    private var writerClosed = false
    private var readerClosed = false

    val input: InputStream = object : InputStream() {
        override fun read(): Int {
            val one = ByteArray(1)
            val count = read(one, 0, 1)
            return if (count < 0) -1 else one[0].toInt() and 0xFF
        }

        override fun read(b: ByteArray, off: Int, len: Int): Int {
            if (len == 0) return 0
            lock.withLock {
                while (true) {
                    if (readerClosed) throw IOException("pipe closed")
                    if (size > 0) break
                    if (writerClosed) return -1
                    changed.await()
                }
                val count = minOf(len, size)
                for (i in 0 until count) {
                    b[off + i] = buffer[(head + i) % buffer.size]
                }
                head = (head + count) % buffer.size
                size -= count
                changed.signalAll()
                return count
            }
        }
    }

    val output: OutputStream = object : OutputStream() {
        override fun write(b: Int) {
            write(byteArrayOf(b.toByte()), 0, 1)
        }

        override fun write(b: ByteArray, off: Int, len: Int) {
            var written = 0
            lock.withLock {
                while (written < len) {
                    if (writerClosed || readerClosed) throw IOException("pipe closed")
                    if (size == buffer.size) {
                        changed.await()
                        continue
                    }
                    val tail = (head + size) % buffer.size
                    buffer[tail] = b[off + written]
                    size++
                    written++
                    changed.signalAll()
                }
            }
        }
    }

    /** The reader sees the end of the stream after the buffered bytes. */
    fun closeWriter() {
        lock.withLock {
            writerClosed = true
            changed.signalAll()
        }
    }

    /** Reads and writes fail from now on. */
    fun closeReader() {
        lock.withLock {
            readerClosed = true
            changed.signalAll()
        }
    }

    private companion object {
        const val DEFAULT_CAPACITY = 4 shl 20
    }
}
