package dev.nightjar.mast.replay.engine

import dev.nightjar.mast.recorder.events.RecordedEvent
import dev.nightjar.mast.recorder.replay.source.RecordedEventDecoder
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.FlowCollector
import kotlinx.coroutines.flow.flow
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.longOrNull
import okio.ByteString
import okio.ByteString.Companion.toByteString
import java.io.BufferedReader
import java.io.IOException
import java.io.InputStream
import java.io.InputStreamReader
import java.util.zip.ZipInputStream

/**
 * The events of a recorder evidence bundle (the export zip): the `event` and `gap` records of its
 * `records.jsonl` file, in file order.
 *
 * - An event record goes back to its recorded row and through the recorder's row decoder, so the
 *   bundle replays the same events that the phone stored.
 * - The bundle names a SIM by its store row ID, not by its slot. Each SIM row ID gets a replay slot
 *   in the order of first use, from 0. An event with no SIM row ID is device-wide. This is the
 *   intended numbering: the bundle does not store the physical slot, so replay slot 0 is the first
 *   SIM seen in the bundle, which can be physical slot 1. The report names SIMs by replay slot.
 * - Each boot ID is its own segment, because the event clock starts again at each boot.
 * - A body that the export redaction removed, a broken record or a record of another type gives
 *   no event: a broken or redacted event is [ReplayInput.Undecodable], another type is skipped.
 * - The chain hashes and the signature are not checked here: the bundle verifier does that.
 *
 * Limits: at most [maxEntries] zip entries are passed over, a line has at most [maxLineChars]
 * characters, and at most [maxSims] SIM row IDs get a slot (later ones are undecodable).
 */
class BundleEventSource(
    private val open: () -> InputStream,
    private val maxEntries: Int = DEFAULT_MAX_ENTRIES,
    private val maxLineChars: Int = DEFAULT_MAX_LINE_CHARS,
    private val maxSims: Int = ReplaySelection.MAX_SIM_SLOTS,
) : ReplaySource {
    init {
        require(maxEntries > 0 && maxLineChars > 0 && maxSims > 0) { "The bundle limits must be positive." }
    }

    override fun inputs(): Flow<ReplayInput> = flow {
        val stream = try {
            open()
        } catch (e: IOException) {
            throw ReplayException("The bundle cannot be opened: ${e.message}", e)
        }
        ZipInputStream(stream.buffered()).use { zip ->
            var entries = 0
            while (true) {
                val entry = try {
                    zip.nextEntry
                } catch (e: IOException) {
                    throw ReplayException("The bundle is not a readable zip file: ${e.message}", e)
                } ?: throw ReplayException("The bundle has no $RECORDS file.")
                entries++
                if (entries > maxEntries) throw ReplayException("The bundle has more than $maxEntries entries before $RECORDS.")
                if (entry.name == RECORDS && !entry.isDirectory) {
                    readRecords(BufferedReader(InputStreamReader(zip, Charsets.UTF_8)))
                    return@flow
                }
            }
        }
    }

    private suspend fun FlowCollector<ReplayInput>.readRecords(reader: BufferedReader) {
        val state = BundleState(maxSims)
        var number = 0L
        while (true) {
            val line = readLine(reader, number + 1) ?: return
            number++
            if (line.isBlank()) continue
            val record = parse(line)
            if (record == null) {
                emit(ReplayInput.Undecodable("$RECORDS line $number: not a JSON record"))
                continue
            }
            val type = (record["type"] as? JsonPrimitive)?.takeIf { it.isString }?.content
            val data = record["data"] as? JsonObject
            when {
                type == TYPE_EVENT && data != null -> emit(state.event(data, number))
                type == TYPE_GAP && data != null -> state.gap(data)?.let { emit(it) }
                type == TYPE_EVENT || type == TYPE_GAP ->
                    emit(ReplayInput.Undecodable("$RECORDS line $number: a $type record without data"))
                else -> Unit
            }
        }
    }

    private fun parse(line: String): JsonObject? = try {
        Json.parseToJsonElement(line) as? JsonObject
    } catch (e: SerializationException) {
        null
    } catch (e: IllegalArgumentException) {
        null
    }

    private fun readLine(reader: BufferedReader, number: Long): String? {
        val out = StringBuilder()
        while (true) {
            val c = try {
                reader.read()
            } catch (e: IOException) {
                throw ReplayException("The bundle cannot be read at $RECORDS line $number: ${e.message}", e)
            }
            when {
                c < 0 -> return if (out.isEmpty()) null else out.toString()
                c == '\n'.code -> return out.removeSuffix("\r").toString()
                out.length >= maxLineChars -> throw ReplayException("$RECORDS line $number is longer than $maxLineChars characters.")
                else -> out.append(c.toChar())
            }
        }
    }

    /** The SIM and boot numbering of one read. */
    private class BundleState(private val maxSims: Int) {
        private val slots = LinkedHashMap<Long, Int>()
        private val boots = LinkedHashMap<String, Int>()

        fun event(data: JsonObject, line: Long): ReplayInput {
            val where = "$RECORDS line $line"
            val bodyType = long(data, "type")?.toInt() ?: return ReplayInput.Undecodable("$where: no body type")
            val payloadValue = data["payload_hex"]
            val payload = when {
                payloadValue == null || payloadValue is JsonNull ->
                    if (bodyType == 0) ByteString.EMPTY else return ReplayInput.Undecodable("$where: the body was removed")
                else -> hex(payloadValue) ?: return ReplayInput.Undecodable("$where: the body is not hexadecimal")
            }
            val rawRefs = data["raw_refs_hex"]?.takeIf { it !is JsonNull }?.let { hex(it) }
            val elapsed = text(data, "ts_elapsed_ns")?.toLongOrNull() ?: long(data, "ts_elapsed_ns")
                ?: return ReplayInput.Undecodable("$where: no elapsed time")
            val sim = when (val simId = data["sim_id"]) {
                null, is JsonNull -> DEVICE
                else -> {
                    val id = (simId as? JsonPrimitive)?.longOrNull ?: return ReplayInput.Undecodable("$where: bad SIM ID")
                    slotOf(id) ?: return ReplayInput.Undecodable("$where: more than $maxSims SIMs")
                }
            }
            val bootId = text(data, "boot_id") ?: RecordedEvent.UNKNOWN_BOOT_ID
            val boot = boots.getOrPut(bootId) { boots.size }
            val row = try {
                RecordedEvent(
                    bootId = bootId,
                    source = long(data, "source")?.toInt() ?: 0,
                    seq = long(data, "seq") ?: 0L,
                    tsElapsedNs = elapsed,
                    tsMs = long(data, "ts_ms") ?: 0L,
                    sim = sim,
                    confidence = long(data, "confidence")?.toInt() ?: 0,
                    backend = text(data, "backend").orEmpty(),
                    type = bodyType,
                    schemaVersion = long(data, "schema_version")?.toInt() ?: 0,
                    payload = payload,
                    rawRefs = rawRefs,
                    // An export of an older app also has an "emergency" value. It is read past: the
                    // call context of a replay comes from the call-state events.
                    cellKey = text(data, "cell_key"),
                )
            } catch (e: IllegalArgumentException) {
                return ReplayInput.Undecodable("$where: ${e.message}")
            }
            val event = RecordedEventDecoder.decode(row) ?: return ReplayInput.Undecodable("$where: the body does not decode")
            return ReplayInput.Event(event, boot)
        }

        fun gap(data: JsonObject): ReplayInput? {
            val cause = text(data, "cause") ?: "unknown"
            val sim = (data["sim_id"] as? JsonPrimitive)?.longOrNull?.let { slots[it] }
            return ReplayInput.Gap(sim, cause)
        }

        private fun slotOf(simId: Long): Int? = slots[simId] ?: if (slots.size < maxSims) {
            slots.size.also { slots[simId] = it }
        } else {
            null
        }

        private fun long(data: JsonObject, key: String): Long? = (data[key] as? JsonPrimitive)?.longOrNull

        private fun text(data: JsonObject, key: String): String? =
            (data[key] as? JsonPrimitive)?.takeIf { it.isString }?.content

        private fun hex(value: JsonElement): ByteString? {
            val text = (value as? JsonPrimitive)?.takeIf { it.isString }?.content ?: return null
            if (text.length % 2 != 0 || text.length > MAX_HEX_CHARS) return null
            val out = ByteArray(text.length / 2)
            for (i in out.indices) {
                val high = Character.digit(text[2 * i], HEX_RADIX)
                val low = Character.digit(text[2 * i + 1], HEX_RADIX)
                if (high < 0 || low < 0) return null
                out[i] = ((high shl NIBBLE_BITS) or low).toByte()
            }
            return out.toByteString()
        }
    }

    companion object {
        /** The records file of a bundle. */
        const val RECORDS: String = "records.jsonl"
        const val DEFAULT_MAX_ENTRIES: Int = 10_000
        const val DEFAULT_MAX_LINE_CHARS: Int = 4 * 1024 * 1024
        private const val TYPE_EVENT = "event"
        private const val TYPE_GAP = "gap"
        private const val DEVICE = -1
        private const val MAX_HEX_CHARS = 2 * DelimitedEventSource.DEFAULT_MAX_EVENT_BYTES
        private const val HEX_RADIX = 16
        private const val NIBBLE_BITS = 4
    }
}
