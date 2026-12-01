package dev.nightjar.mast.app.wiring.research

import dev.nightjar.mast.research.livelog.data.ConsoleSource
import dev.nightjar.mast.research.livelog.data.RawConsoleLine
import dev.nightjar.mast.research.livelog.data.RawConsoleStream
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.transform
import nightjar.contract.v1.RawBatch
import nightjar.contract.v1.StreamKind
import okio.ByteString

/**
 * The raw streams of the live console over the raw research batches of the bridge client.
 *
 * Lines flow only while research mode is on: a batch that arrives while it is off is dropped
 * here, so nothing raw reaches the screen outside research mode. The client asks the bridge for
 * the raw streams only in a research session.
 *
 * Each record becomes one line. A debug-string record that is printable text shows as text; any
 * other record shows its first bytes as hex with its size. The console masks identifiers in the
 * text before it shows a line.
 *
 * @param batches the raw batches of the bridge client.
 * @param researchOn true while research mode is on. A value that is not known is false.
 * @param wallMs the wall clock that stamps the arrival time of each line.
 */
class BridgeRawConsoleStream(
    private val batches: Flow<RawBatch>,
    private val researchOn: () -> Boolean,
    private val wallMs: () -> Long,
) : RawConsoleStream {

    override fun lines(): Flow<RawConsoleLine> = batches.transform { batch ->
        if (!researchOn()) return@transform
        val source = sourceOf(batch.stream) ?: return@transform
        val atMs = wallMs()
        for (record in batch.records.take(MAX_LINES_PER_BATCH)) {
            emit(RawConsoleLine(atMs = atMs, sim = DEVICE_SIM, source = source, text = textOf(source, record.nightjar_contract_v1_bytes)))
        }
    }

    companion object {
        /** Raw records are not tied to one SIM slot. */
        const val DEVICE_SIM: Int = -1

        /** The most lines taken from one batch, so one burst cannot flood the console buffer. */
        const val MAX_LINES_PER_BATCH: Int = 512

        /** The most bytes of one record that a line shows as hex. */
        const val MAX_HEX_BYTES: Int = 64

        /** The most characters of a text record. */
        const val MAX_TEXT_CHARS: Int = 400

        /** The console source of a raw stream, or null for a stream the console does not show. */
        fun sourceOf(stream: StreamKind): ConsoleSource? = when (stream) {
            StreamKind.STREAM_KIND_RAW_F3 -> ConsoleSource.F3
            StreamKind.STREAM_KIND_RAW_META -> ConsoleSource.META
            StreamKind.STREAM_KIND_QMI_INDICATIONS -> ConsoleSource.QMI
            else -> null
        }

        /** The line text of one record. */
        fun textOf(source: ConsoleSource, bytes: ByteString): String {
            if (bytes.size == 0) return "(empty)"
            if (source == ConsoleSource.F3) printableText(bytes)?.let { return it }
            val shown = bytes.substring(0, minOf(bytes.size, MAX_HEX_BYTES)).hex()
            val more = if (bytes.size > MAX_HEX_BYTES) " …" else ""
            return "${bytes.size} B · $shown$more"
        }

        /** The record as one line of text, or null when it is not printable UTF-8 text. */
        private fun printableText(bytes: ByteString): String? {
            val text = bytes.utf8().trimEnd('\u0000', '\n', '\r', ' ')
            if (text.isEmpty() || text.contains('�')) return null
            if (text.any { it.isISOControl() && it != '\t' && it != '\n' && it != '\r' }) return null
            val oneLine = text.replace('\n', ' ').replace('\r', ' ').replace('\t', ' ')
            return if (oneLine.length > MAX_TEXT_CHARS) oneLine.take(MAX_TEXT_CHARS) + " …" else oneLine
        }
    }
}
