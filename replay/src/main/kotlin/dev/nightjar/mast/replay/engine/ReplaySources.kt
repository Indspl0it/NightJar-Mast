package dev.nightjar.mast.replay.engine

import dev.nightjar.mast.recorder.replay.source.RecordedEventSource
import dev.nightjar.mast.recorder.replay.source.ReplayItem
import dev.nightjar.mast.recorder.replay.source.ReplayRange
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.map
import nightjar.contract.v1.NormalizedEvent
import java.io.BufferedReader
import java.io.IOException
import java.io.InputStream
import java.io.Reader

/** One item that a replay source gives. */
sealed interface ReplayInput {
    /**
     * One event.
     *
     * @property boot the boot of the event, when the source knows it. A change of boot starts a new
     *   segment, because the event clock starts again at each boot.
     */
    data class Event(val event: NormalizedEvent, val boot: Int? = null) : ReplayInput

    /** A record that holds no readable event. [reason] names the place and the problem. */
    data class Undecodable(val reason: String) : ReplayInput

    /**
     * A time without recording. Nothing that happened in it is known.
     *
     * @property sim the SIM slot of the gap, or null for the whole phone.
     */
    data class Gap(val sim: Int?, val cause: String) : ReplayInput
}

/**
 * Where a replay reads its events. [inputs] gives a new flow on each call. The flow reads in the
 * collector's context, so a caller on the main thread moves it to an I/O dispatcher. A source that
 * cannot go on (a broken frame, an I/O error) ends the flow with a [ReplayException].
 */
fun interface ReplaySource {
    fun inputs(): Flow<ReplayInput>
}

/**
 * Length-delimited `NormalizedEvent` protobuf: each event is a base-128 varint byte count and then
 * that many bytes. This is also the output of the bridge host decoder for raw DIAG captures.
 *
 * - A frame that does not decode is [ReplayInput.Undecodable] and the next frame is read, because
 *   the length still marks where it ends.
 * - A length over [maxEventBytes], a varint longer than 5 bytes, or a stream that ends inside a
 *   frame ends the flow with a [ReplayException]: the framing is lost.
 */
class DelimitedEventSource(
    private val open: () -> InputStream,
    private val maxEventBytes: Int = DEFAULT_MAX_EVENT_BYTES,
) : ReplaySource {
    init {
        require(maxEventBytes in 1..HARD_MAX_EVENT_BYTES) { "The event limit is from 1 to $HARD_MAX_EVENT_BYTES bytes." }
    }

    override fun inputs(): Flow<ReplayInput> = flow {
        val stream = try {
            open()
        } catch (e: IOException) {
            throw ReplayException("The event file cannot be opened: ${e.message}", e)
        }
        stream.buffered().use { input ->
            var frame = 0L
            var offset = 0L
            while (true) {
                val length = readLength(input, offset) ?: break
                val bytes = try {
                    input.readNBytes(length)
                } catch (e: IOException) {
                    throw ReplayException("The event file cannot be read at byte $offset: ${e.message}", e)
                }
                if (bytes.size != length) throw ReplayException("The event file ends inside frame $frame.")
                emit(decode(bytes, frame))
                offset += length.toLong() + varintSize(length)
                frame++
            }
        }
    }

    /** The next frame length, or null at the clean end of the stream. */
    private fun readLength(input: InputStream, offset: Long): Int? {
        var value = 0L
        var shift = 0
        for (index in 0 until MAX_VARINT_BYTES) {
            val byte = try {
                input.read()
            } catch (e: IOException) {
                throw ReplayException("The event file cannot be read at byte $offset: ${e.message}", e)
            }
            if (byte < 0) {
                if (index == 0) return null
                throw ReplayException("The event file ends inside a length at byte $offset.")
            }
            value = value or ((byte and VARINT_MASK).toLong() shl shift)
            if (byte and VARINT_MORE == 0) {
                if (value > maxEventBytes) {
                    throw ReplayException("A frame at byte $offset is $value bytes, more than the limit $maxEventBytes.")
                }
                return value.toInt()
            }
            shift += VARINT_SHIFT
        }
        throw ReplayException("A frame length at byte $offset is longer than $MAX_VARINT_BYTES bytes.")
    }

    private fun decode(bytes: ByteArray, frame: Long): ReplayInput = try {
        ReplayInput.Event(NormalizedEvent.ADAPTER.decode(bytes))
    } catch (e: IOException) {
        ReplayInput.Undecodable("frame $frame: ${e.message ?: "not an event"}")
    } catch (e: IllegalStateException) {
        ReplayInput.Undecodable("frame $frame: ${e.message ?: "not an event"}")
    } catch (e: IllegalArgumentException) {
        ReplayInput.Undecodable("frame $frame: ${e.message ?: "not an event"}")
    }

    private fun varintSize(value: Int): Int {
        var rest = value ushr VARINT_SHIFT
        var size = 1
        while (rest != 0) {
            rest = rest ushr VARINT_SHIFT
            size++
        }
        return size
    }

    companion object {
        const val DEFAULT_MAX_EVENT_BYTES: Int = 1024 * 1024
        const val HARD_MAX_EVENT_BYTES: Int = 16 * 1024 * 1024
        private const val MAX_VARINT_BYTES = 5
        private const val VARINT_MASK = 0x7F
        private const val VARINT_MORE = 0x80
        private const val VARINT_SHIFT = 7
    }
}

/**
 * Turns one NDJSON line into an event. Returns null for a line that is not an event (for example
 * the context line of a fixture). Throws (any exception) for a line that should be an event and is not.
 *
 * The proto3 JSON reader is not part of the app: the command-line replay and the tests give it.
 */
fun interface EventLineDecoder {
    fun decode(line: String): NormalizedEvent?
}

/**
 * Newline-delimited JSON: one proto3 JSON `NormalizedEvent` per line, read by [decoder].
 *
 * - An empty line is skipped. A line that [decoder] refuses is [ReplayInput.Undecodable].
 * - A line longer than [maxLineChars] ends the flow with a [ReplayException]: the file is not NDJSON.
 */
class NdjsonEventSource(
    private val open: () -> Reader,
    private val decoder: EventLineDecoder,
    private val maxLineChars: Int = DEFAULT_MAX_LINE_CHARS,
) : ReplaySource {
    init {
        require(maxLineChars > 0) { "The line limit must be positive." }
    }

    override fun inputs(): Flow<ReplayInput> = flow {
        val reader = try {
            open()
        } catch (e: IOException) {
            throw ReplayException("The event file cannot be opened: ${e.message}", e)
        }
        BufferedReader(reader).use { lines ->
            var number = 0L
            while (true) {
                val line = readLine(lines, number + 1) ?: break
                number++
                if (line.isBlank()) continue
                val input = try {
                    decoder.decode(line)?.let { ReplayInput.Event(it) }
                } catch (e: CancellationException) {
                    throw e
                } catch (@Suppress("TooGenericExceptionCaught") e: Exception) {
                    // A decoder can throw a checked exception too (a Kotlin decoder does not declare
                    // it). Every failure of one line marks that line, not the whole file.
                    ReplayInput.Undecodable("line $number: ${e.message ?: e.javaClass.simpleName}")
                }
                if (input != null) emit(input)
            }
        }
    }

    /** Reads one line with a bounded buffer, or null at the end. */
    private fun readLine(reader: BufferedReader, number: Long): String? {
        val out = StringBuilder()
        while (true) {
            val c = try {
                reader.read()
            } catch (e: IOException) {
                throw ReplayException("The event file cannot be read at line $number: ${e.message}", e)
            }
            when {
                c < 0 -> return if (out.isEmpty()) null else out.toString()
                c == '\n'.code -> return out.removeSuffix("\r").toString()
                out.length >= maxLineChars -> throw ReplayException("Line $number is longer than $maxLineChars characters.")
                else -> out.append(c.toChar())
            }
        }
    }

    companion object {
        const val DEFAULT_MAX_LINE_CHARS: Int = 1024 * 1024
    }
}

/**
 * The events that the recorder stored on the phone, for the on-phone replay. Each boot of the
 * recording is its own segment, and the recorder's monitoring gaps come as gaps.
 */
class RecordedReplaySource(
    private val source: RecordedEventSource,
    private val range: ReplayRange,
) : ReplaySource {
    override fun inputs(): Flow<ReplayInput> = source.replay(range).map { item ->
        when (item) {
            is ReplayItem.Event -> item.event?.let { ReplayInput.Event(it, boot = item.bootIndex) }
                ?: ReplayInput.Undecodable("recorded event ${item.row.seq} of boot ${item.bootIndex}")
            is ReplayItem.Gap -> ReplayInput.Gap(item.gap.sim, item.gap.cause)
        }
    }
}
