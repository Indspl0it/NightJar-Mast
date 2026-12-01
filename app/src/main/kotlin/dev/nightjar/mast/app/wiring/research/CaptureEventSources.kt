package dev.nightjar.mast.app.wiring.research

import dev.nightjar.mast.backend.bridgeclient.command.BridgeCaptureDecode
import dev.nightjar.mast.backend.bridgeclient.ipc.BridgeReply
import dev.nightjar.mast.backend.bridgeclient.ipc.BridgeReplyReasons
import dev.nightjar.mast.dal.api.model.CommandOutcome
import dev.nightjar.mast.replay.engine.DelimitedEventSource
import dev.nightjar.mast.replay.engine.ReplayInput
import dev.nightjar.mast.replay.engine.ReplaySource
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.withContext
import nightjar.contract.v1.ExtStatus
import nightjar.contract.v1.NormalizedEvent
import nightjar.contract.v1.OfflineDecodeRequest
import nightjar.contract.v1.OfflineDecodeResult
import okio.ByteString
import okio.ByteString.Companion.toByteString
import java.io.File
import java.io.OutputStream
import java.io.IOException
import java.io.InputStream
import java.util.UUID

/** An offline decode that did not give events. [reason] is a short technical code. */
class CaptureDecodeException(val reason: String) : Exception(reason)

/** Sends the pieces of a capture to the bridge for decoding, and gives each answer part to [onResult]. */
fun interface OfflineDecodeSender {
    suspend fun send(
        format: OfflineDecodeRequest.Format,
        chunks: Flow<ByteString>,
        onResult: suspend (OfflineDecodeResult) -> Unit,
    ): BridgeReply<OfflineDecodeResult>
}

/**
 * Decodes a modem log capture (QMDL) offline through the bridge.
 *
 * The bridge decodes with the same decoders as the live log path.
 *
 * - With [offlineDecode], the capture goes to the bridge in frames, straight from [plain]: the
 *   plain capture is never copied to disk. The decoded events are written to a file in [folder]
 *   (events only), given to the caller and deleted. When the bridge does not know the frame
 *   (`unsupported`), the file path below is used.
 * - Otherwise this class copies the plain capture into [folder] (inside the app data folder, the
 *   only place the bridge reads), asks the bridge with [decode], gives the events to the caller and
 *   deletes both files, also when the caller fails or is cancelled.
 *
 * Nothing leaves the phone, and the files live only for the time of the decode.
 *
 * @param folder The folder `no_backup/replay_decode` of the app data folder.
 * @param decode Asks the bridge to decode the file at the given path.
 * @param io Where the file work runs.
 * @param offlineDecode The frame path, or null for the file path only.
 */
class BridgeCaptureEvents(
    private val folder: () -> File,
    private val decode: suspend (path: String) -> CommandOutcome,
    private val io: CoroutineDispatcher,
    private val newName: () -> String = { UUID.randomUUID().toString() },
    private val offlineDecode: OfflineDecodeSender? = null,
) {
    /**
     * Decodes the capture that [plain] opens and runs [use] on its events. [use] may read the
     * source more than once. The files are gone when this returns.
     *
     * @throws CaptureDecodeException when the capture is too large or the bridge gives no events.
     */
    suspend fun <T> withEvents(plain: () -> InputStream, use: suspend (ReplaySource) -> T): T {
        val sender = offlineDecode
        if (sender != null) {
            val streamed = withStreamedEvents(sender, plain, use)
            if (streamed !== Unsupported) {
                @Suppress("UNCHECKED_CAST")
                return streamed as T
            }
        }
        val input = File(prepareFolder(), newName() + QMDL_SUFFIX)
        var output: File? = null
        try {
            copy(plain, input)
            val outcome = decode(input.absolutePath)
            val result = BridgeCaptureDecode.of(outcome) ?: throw CaptureDecodeException(reasonOf(outcome))
            val events = File(result.outputPath)
            output = events
            return use(DelimitedEventSource({ events.inputStream() }))
        } finally {
            withContext(NonCancellable + io) {
                input.delete()
                output?.delete()
                File(input.path + EVENTS_SUFFIX).delete()
                File(input.path + TEMP_SUFFIX).delete()
            }
        }
    }

    /** The frame path. Gives [Unsupported] (nothing was decoded) when the bridge has no such frame. */
    private suspend fun <T> withStreamedEvents(
        sender: OfflineDecodeSender,
        plain: () -> InputStream,
        use: suspend (ReplaySource) -> T,
    ): Any? {
        val events = File(prepareFolder(), newName() + EVENTS_SUFFIX)
        try {
            val sink = withContext(io) { openSink(events) }
            val reply = sink.use {
                val chunks = flow {
                    var total = 0L
                    plain().use { source ->
                        val buffer = ByteArray(BUFFER_BYTES)
                        while (true) {
                            val read = source.read(buffer)
                            if (read < 0) break
                            total += read
                            if (total > MAX_BYTES) throw CaptureDecodeException("capture_too_large")
                            emit(buffer.toByteString(0, read))
                        }
                    }
                }.flowOn(io)
                try {
                    sender.send(OfflineDecodeRequest.Format.FORMAT_QMDL, chunks) { part ->
                        if (part.status != ExtStatus.EXT_STATUS_OK) {
                            throw CaptureDecodeException(part.error_code.ifEmpty { "decode_failed" })
                        }
                        withContext(io) { part.events.forEach { writeDelimited(sink, it) } }
                    }
                } catch (_: IOException) {
                    throw CaptureDecodeException("capture_unreadable")
                } catch (_: java.security.GeneralSecurityException) {
                    throw CaptureDecodeException("capture_unreadable")
                }
            }
            when (reply) {
                is BridgeReply.Answered ->
                    if (reply.value.status != ExtStatus.EXT_STATUS_OK) {
                        throw CaptureDecodeException(reply.value.error_code.ifEmpty { "decode_failed" })
                    }
                is BridgeReply.NotSent ->
                    if (reply.reason == BridgeReplyReasons.UNSUPPORTED) return Unsupported
                    else throw CaptureDecodeException(reply.reason)
                is BridgeReply.Unknown -> throw CaptureDecodeException(reply.reason)
            }
            return use(DelimitedEventSource({ events.inputStream() }))
        } finally {
            withContext(NonCancellable + io) { events.delete() }
        }
    }

    private fun openSink(file: File): OutputStream = file.outputStream().buffered()

    /** One event as a base-128 varint byte count and the event bytes: the format of [DelimitedEventSource]. */
    private fun writeDelimited(sink: OutputStream, event: NormalizedEvent) {
        val bytes = NormalizedEvent.ADAPTER.encode(event)
        var length = bytes.size
        while (length >= VARINT_MORE) {
            sink.write((length and VARINT_MASK) or VARINT_MORE)
            length = length ushr VARINT_SHIFT
        }
        sink.write(length)
        sink.write(bytes)
    }

    private suspend fun prepareFolder(): File = withContext(io) {
        val dir = folder()
        if (!dir.isDirectory && !dir.mkdirs()) throw CaptureDecodeException("decode_folder")
        dir
    }

    private suspend fun copy(plain: () -> InputStream, target: File) = withContext(io) {
        try {
            plain().use { source ->
                target.outputStream().use { sink ->
                    val buffer = ByteArray(BUFFER_BYTES)
                    var total = 0L
                    while (true) {
                        val read = source.read(buffer)
                        if (read < 0) break
                        total += read
                        if (total > MAX_BYTES) throw CaptureDecodeException("capture_too_large")
                        sink.write(buffer, 0, read)
                    }
                }
            }
        } catch (e: CaptureDecodeException) {
            throw e
        } catch (_: IOException) {
            throw CaptureDecodeException("capture_unreadable")
        } catch (_: java.security.GeneralSecurityException) {
            throw CaptureDecodeException("capture_unreadable")
        }
    }

    companion object {
        /** The largest capture that the bridge decodes: 64 MiB. */
        const val MAX_BYTES: Long = 64L * 1024 * 1024

        /** The folder name inside the no-backup folder. The bridge allows only this name. */
        const val FOLDER: String = "replay_decode"

        private const val QMDL_SUFFIX = ".qmdl"
        private const val EVENTS_SUFFIX = ".events"
        private const val TEMP_SUFFIX = ".events.tmp"
        private const val BUFFER_BYTES = 64 * 1024
        private const val VARINT_MORE = 0x80
        private const val VARINT_MASK = 0x7F
        private const val VARINT_SHIFT = 7

        /** Marks that the frame path did not run, so the file path does. */
        private val Unsupported = Any()

        /** The short reason for an outcome that gave no events. */
        fun reasonOf(outcome: CommandOutcome): String = when (outcome) {
            is CommandOutcome.Refused -> outcome.detail.ifEmpty { "decode_refused" }
            is CommandOutcome.Failed -> outcome.error.ifEmpty { "decode_failed" }
            CommandOutcome.Timeout -> "decode_timeout"
            CommandOutcome.Unsupported -> "bridge_cannot_decode"
            is CommandOutcome.Success -> "decode_no_result"
        }
    }
}

/**
 * Gives each event of [inner] a wall time that is [wallBaseMs] plus the time since the first event.
 *
 * A file has no wall clock: the bridge gives events with the modem time only. The analyzers and the
 * replay clock read the wall time, so the events of a file get a time that starts at [wallBaseMs].
 * With a base of 1 the findings are in trace milliseconds (plus 1); with an import time as base
 * they read as a time of the day.
 */
class RebasedEventSource(
    private val inner: ReplaySource,
    private val wallBaseMs: Long,
) : ReplaySource {
    override fun inputs(): Flow<ReplayInput> = flow {
        var first: Long? = null
        inner.inputs().collect { input ->
            if (input is ReplayInput.Event) {
                val elapsed = input.event.ts_elapsed_ns
                val start = first ?: elapsed.also { first = it }
                val offsetMs = (elapsed - start).coerceAtLeast(0L) / NANOS_PER_MILLI
                emit(input.copy(event = input.event.copy(ts_wall_ms = wallBaseMs + offsetMs)))
            } else {
                emit(input)
            }
        }
    }

    private companion object {
        const val NANOS_PER_MILLI = 1_000_000L
    }
}
