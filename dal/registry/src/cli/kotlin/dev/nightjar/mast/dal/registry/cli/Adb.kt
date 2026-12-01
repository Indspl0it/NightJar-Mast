package dev.nightjar.mast.dal.registry.cli

import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.util.concurrent.TimeUnit

/** The result of one adb call. */
sealed interface AdbResult {
    /**
     * adb ran and ended.
     *
     * @property exitCode the exit code of adb (with the shell protocol: of the command on the phone).
     * @property stdout the standard output, at most [ProcessAdb.MAX_OUTPUT_BYTES].
     * @property stderr the error output as text, at most [ProcessAdb.MAX_OUTPUT_BYTES].
     * @property truncated true when an output was longer than the limit and was cut.
     */
    class Finished(
        val exitCode: Int,
        val stdout: ByteArray,
        val stderr: String,
        val truncated: Boolean = false,
    ) : AdbResult {
        /** The standard output as UTF-8 text without the line break at the end. */
        val text: String get() = stdout.toString(Charsets.UTF_8).trimEnd('\r', '\n')
    }

    /** adb could not be started, for example because it is not installed. */
    class NotStarted(val reason: String) : AdbResult

    /** adb did not end in time and was stopped. */
    data object TimedOut : AdbResult
}

/** Runs adb with arguments. The arguments go to adb as they are, never through a host shell. */
fun interface Adb {
    fun run(args: List<String>, timeoutMs: Long): AdbResult
}

/**
 * Runs the adb program at [adbPath], for the phone with [serial] (or the only phone when null).
 *
 * The output of each call is read on two threads so that a full pipe never stops adb, and each
 * output is cut at [MAX_OUTPUT_BYTES].
 */
class ProcessAdb(private val adbPath: String, private val serial: String?) : Adb {
    override fun run(args: List<String>, timeoutMs: Long): AdbResult {
        val command = buildList {
            add(adbPath)
            if (serial != null) {
                add("-s")
                add(serial)
            }
            addAll(args)
        }
        val process = try {
            // Host-only: this source set runs on the contributor's computer and never goes into the
            // APK. The command is a fixed argument list (adb, the validated serial, then the fixed
            // arguments of DeviceDraft), never a shell string and never caller text.
            ProcessBuilder(command).start()
        } catch (e: IOException) {
            return AdbResult.NotStarted(e.message ?: e.javaClass.simpleName)
        } catch (e: SecurityException) {
            return AdbResult.NotStarted(e.message ?: e.javaClass.simpleName)
        }
        process.outputStream.close()
        val out = BoundedReader(process.inputStream)
        val err = BoundedReader(process.errorStream)
        val outThread = Thread(out, "adb-stdout").apply { isDaemon = true; start() }
        val errThread = Thread(err, "adb-stderr").apply { isDaemon = true; start() }
        val ended = try {
            process.waitFor(timeoutMs, TimeUnit.MILLISECONDS)
        } catch (e: InterruptedException) {
            process.destroyForcibly()
            Thread.currentThread().interrupt()
            return AdbResult.TimedOut
        }
        if (!ended) {
            process.destroyForcibly()
            return AdbResult.TimedOut
        }
        outThread.join(JOIN_MS)
        errThread.join(JOIN_MS)
        return AdbResult.Finished(
            exitCode = process.exitValue(),
            stdout = out.bytes(),
            stderr = err.bytes().toString(Charsets.UTF_8),
            truncated = out.truncated || err.truncated,
        )
    }

    private class BoundedReader(private val input: InputStream) : Runnable {
        private val buffer = ByteArrayOutputStream()

        @Volatile var truncated: Boolean = false
            private set

        override fun run() {
            val chunk = ByteArray(CHUNK_BYTES)
            try {
                input.use {
                    while (true) {
                        val n = it.read(chunk)
                        if (n < 0) break
                        synchronized(buffer) {
                            val room = MAX_OUTPUT_BYTES - buffer.size()
                            if (n > room) truncated = true
                            if (room > 0) buffer.write(chunk, 0, minOf(n, room))
                        }
                    }
                }
            } catch (_: IOException) {
                // The process ended or was stopped; keep what was read.
            }
        }

        fun bytes(): ByteArray = synchronized(buffer) { buffer.toByteArray() }
    }

    companion object {
        /** The most bytes kept of one output: 8 MiB. A draft is far smaller. */
        const val MAX_OUTPUT_BYTES: Int = 8 * 1024 * 1024
        private const val CHUNK_BYTES = 64 * 1024
        private const val JOIN_MS = 5_000L
    }
}
