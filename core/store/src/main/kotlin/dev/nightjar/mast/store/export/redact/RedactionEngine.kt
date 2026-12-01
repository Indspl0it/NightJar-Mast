package dev.nightjar.mast.store.export.redact

import dev.nightjar.mast.store.export.chain.ChainHash
import dev.nightjar.mast.store.export.chain.JsonArray
import dev.nightjar.mast.store.export.chain.JsonBool
import dev.nightjar.mast.store.export.chain.JsonInt
import dev.nightjar.mast.store.export.chain.JsonNull
import dev.nightjar.mast.store.export.chain.JsonObject
import dev.nightjar.mast.store.export.chain.JsonString
import dev.nightjar.mast.store.export.chain.JsonValue
import dev.nightjar.mast.store.export.collect.CollectedRecord
import dev.nightjar.mast.store.export.collect.LocationFields
import nightjar.contract.v1.GenericEvent
import nightjar.contract.v1.PositionObserved
import java.io.IOException
import java.math.BigDecimal
import java.math.RoundingMode

/** Why the engine left a record out of the export. */
enum class DropReason {
    /** The record holds SIM manager (mmgsdi) data. It is never exported, in any profile. */
    SIM_MANAGER_DATA,

    /** A raw file. The default profile leaves out raw captures, because their bytes are not scanned. */
    RAW_FILE_EXCLUDED,

    /** The data is nested deeper than the engine checks, so it cannot be shown to be safe. */
    TOO_DEEP,

    /** A position fix. The user did not choose to include the location. */
    LOCATION_EXCLUDED,
}

/** The result of the redaction of one record. */
sealed interface RedactionResult {
    /**
     * The record goes into the export.
     *
     * @property record the redacted record. The type and the time are unchanged.
     * @property maskedValues the number of values that were masked or replaced.
     * @property roundedLocations the number of location values that were rounded or made coarser.
     * @property nulledByteFields the number of byte fields set to null because the own identifiers
     *   were unknown (see [RedactionEngine.ownIdentifiersUnknown]).
     */
    data class Kept(
        val record: CollectedRecord,
        val maskedValues: Int,
        val roundedLocations: Int,
        val nulledByteFields: Int = 0,
    ) : RedactionResult

    /** The record does not go into the export. */
    data class Dropped(val reason: DropReason) : RedactionResult
}

/**
 * Redacts the records of an export before they enter the hash chain.
 *
 * Both profiles drop a record that holds SIM manager data: a string anywhere in the record that holds
 * `mmgsdi` (any letter case, also percent-encoded), the same text as ASCII or UTF-16 in a `_hex` byte
 * field, or a flag of [SIM_MANAGER_FLAGS] at any depth that is true or 1. Such data is never exported
 * unredacted. Both profiles also drop a record nested deeper than [MAX_DEPTH], because the check
 * cannot cover it, and mask whole any string that stays percent-encoded after the last decode round.
 *
 * Event bodies: a position fix is decoded and its coordinates are rounded to 0.01 degree. A generic
 * event is decoded and its text is scanned. A body that does not decode becomes null.
 *
 * The [RedactionProfile.UNREDACTED] profile keeps every other record unchanged: identifiers raw,
 * locations not rounded, raw files kept.
 *
 * The [RedactionProfile.DEFAULT] profile:
 * - drops `raw_file` records, so raw QMDL and PCAP captures are not exported;
 * - replaces the own identifiers ([OwnIdentifiers]) in every string, every `_hex` byte field and every
 *   integer that equals one;
 * - applies the [TextScrubber] rules to free-text fields and to unknown fields;
 * - rounds coordinates to 0.01 degree, makes map tiles coarser than 0.01 degree and masks a place key
 *   that is not a coordinate pair;
 * - redacts every field that [RedactionSchema] does not know: unknown never reads safe.
 *
 * A string that holds percent escapes is also checked in its decoded form. When the decoded form
 * holds a match, the redacted decoded form replaces the string.
 *
 * When [includeLocation] is false, both profiles drop every position fix and set every location
 * field of [LocationFields] to null (the learned place of an incident, the region box and the tile of
 * a map download). An object whose fields all become null, such as the region box, is null as a whole. With true the location stays and the profile decides how exact it is.
 *
 * The engine is pure and has no state: the same record always gives the same result, so the hash
 * chain of an export can be made again. It is safe to use from more than one thread.
 */
class RedactionEngine(
    val profile: RedactionProfile,
    ownIdentifiers: OwnIdentifiers = OwnIdentifiers.NONE,
    val includeLocation: Boolean = true,
) {
    private val matcher = OwnIdentifierMatcher(ownIdentifiers)

    /**
     * True when the default profile runs without any own identifier. The engine then cannot search
     * the byte fields, so it sets every `_hex` field to null. The bundle states that the own
     * identifiers were unknown.
     */
    val ownIdentifiersUnknown: Boolean = profile == RedactionProfile.DEFAULT && matcher.isEmpty

    /** True when the file at [path] under `raw/` may go into the export with this profile. */
    @Suppress("UNUSED_PARAMETER")
    fun includesRawFile(path: String): Boolean = profile == RedactionProfile.UNREDACTED

    /** Redacts one record. The keys keep their order. */
    fun redact(record: CollectedRecord): RedactionResult {
        if (includeLocation) return redactRecord(record)
        if (isPositionFix(record)) return RedactionResult.Dropped(DropReason.LOCATION_EXCLUDED)
        return redactRecord(withoutLocation(record))
    }

    private fun isPositionFix(record: CollectedRecord): Boolean =
        record.type == EVENT && (record.data.fields[EVENT_TYPE] as? JsonInt)?.value == POSITION_OBSERVED

    /** [record] with each location field of its type set to null. */
    private fun withoutLocation(record: CollectedRecord): CollectedRecord {
        val paths = LocationFields.forType(record.type).keys
        if (paths.isEmpty()) return record
        var data: JsonValue = record.data
        for (path in paths) data = nullAt(data, path.split('.'))
        return CollectedRecord(record.type, record.ts, data as JsonObject)
    }

    private fun nullAt(value: JsonValue, path: List<String>): JsonValue {
        val obj = value as? JsonObject ?: return value
        val key = path.first()
        val rest = path.drop(1)
        val name = key.removeSuffix("[]")
        val child = obj.fields[name] ?: return value
        val replaced: JsonValue = when {
            rest.isEmpty() -> JsonNull
            key.endsWith("[]") -> (child as? JsonArray)?.let { arr -> JsonArray(arr.items.map { nullAt(it, rest) }) } ?: child
            // A nested object whose every field is null now (the region box) is null as a whole.
            else -> nullAt(child, rest).let { inner ->
                if (inner is JsonObject && inner.fields.isNotEmpty() && inner.fields.values.all { it == JsonNull }) JsonNull else inner
            }
        }
        return JsonObject(LinkedHashMap(obj.fields).apply { put(name, replaced) })
    }

    private fun redactRecord(record: CollectedRecord): RedactionResult {
        if (depthOf(record.data, 1) > MAX_DEPTH) return RedactionResult.Dropped(DropReason.TOO_DEEP)
        if (holdsSimManagerData(record.data)) return RedactionResult.Dropped(DropReason.SIM_MANAGER_DATA)
        if (profile == RedactionProfile.UNREDACTED) {
            // A value that stays encoded after the last decode round could hide SIM manager text.
            val tally = Tally()
            val cleaned = maskUndecodable(record.data, tally) as JsonObject
            if (tally.masked == 0) return RedactionResult.Kept(record, 0, 0)
            return RedactionResult.Kept(CollectedRecord(record.type, record.ts, cleaned), tally.masked, 0)
        }
        if (record.type == RAW_FILE) return RedactionResult.Dropped(DropReason.RAW_FILE_EXCLUDED)
        val tally = Tally()
        val body = if (record.type == EVENT) redactEventBody(record.data, tally) else record.data
        val data = redactObject(record.type, "", body, tally)
        return RedactionResult.Kept(
            CollectedRecord(record.type, record.ts, data),
            tally.masked,
            tally.rounded,
            tally.nulledByteFields,
        )
    }

    private class Tally {
        var masked = 0
        var rounded = 0
        var nulledByteFields = 0
    }

    /** [value] with every string that stays encoded after the last decode round masked whole. */
    private fun maskUndecodable(value: JsonValue, tally: Tally): JsonValue = when (value) {
        is JsonString -> if (TextScrubber.decode(value.value).second) {
            value
        } else {
            tally.masked++
            JsonString(MASK)
        }
        is JsonObject -> JsonObject(value.fields.mapValues { (_, v) -> maskUndecodable(v, tally) })
        is JsonArray -> JsonArray(value.items.map { maskUndecodable(it, tally) })
        is JsonInt, is JsonBool, JsonNull -> value
    }

    // ---- Event bodies ------------------------------------------------------------------------

    /**
     * Event bodies whose fields the byte scan cannot redact: a position fix holds exact coordinates,
     * and a generic event holds free text. The body is decoded, redacted and encoded again. A body
     * that does not decode becomes null. Other event types keep their body for the byte scan.
     *
     * Unknown never reads safe: when the type is absent or not an integer, the body could be a
     * position fix, so it becomes null. A position or generic body that is not valid hex becomes
     * null too. An absent or null body stays as it is.
     */
    private fun redactEventBody(data: JsonObject, tally: Tally): JsonObject {
        val payload = data.fields[PAYLOAD]
        if (payload == null || payload == JsonNull) return data
        val type = (data.fields[EVENT_TYPE] as? JsonInt)?.value ?: return withPayload(data, nulled(tally))
        if (type != POSITION_OBSERVED && type != GENERIC_EVENT) return data
        val bytes = (payload as? JsonString)?.let { ByteHex.decode(it.value) }
            ?: return withPayload(data, nulled(tally))
        val replaced = try {
            if (type == POSITION_OBSERVED) roundedPosition(bytes, tally) else scrubbedGeneric(bytes, tally)
        } catch (e: IOException) {
            null
        } catch (e: IllegalArgumentException) {
            null
        } catch (e: IllegalStateException) {
            null
        }
        val value: JsonValue = if (replaced == null) nulled(tally) else JsonString(ChainHash.toHex(replaced))
        return withPayload(data, value)
    }

    /** [data] with [value] as its body. Putting a key that is there keeps its place in the map. */
    private fun withPayload(data: JsonObject, value: JsonValue): JsonObject =
        JsonObject(LinkedHashMap(data.fields).apply { put(PAYLOAD, value) })

    /** The position body with coordinates rounded to 0.01 degree, or null when they are out of range. */
    private fun roundedPosition(bytes: ByteArray, tally: Tally): ByteArray? {
        val body = PositionObserved.ADAPTER.decode(bytes)
        val lat = body.lat_e7.toLong()
        val lon = body.lon_e7.toLong()
        if (lat > MAX_LAT_E7 || lat < -MAX_LAT_E7 || lon > MAX_E7 || lon < -MAX_E7) return null
        val roundedLat = roundE7(lat)
        val roundedLon = roundE7(lon)
        if (roundedLat != lat || roundedLon != lon) tally.rounded++
        // A rounded fix is no better than the rounding step. Unknown fields are not copied.
        val accuracy = if (Integer.compareUnsigned(body.accuracy_m, ROUNDED_ACCURACY_M) < 0) {
            ROUNDED_ACCURACY_M
        } else {
            body.accuracy_m
        }
        val rounded = PositionObserved(
            provider = body.provider,
            lat_e7 = roundedLat.toInt(),
            lon_e7 = roundedLon.toInt(),
            accuracy_m = accuracy,
            valid = body.valid,
        )
        return PositionObserved.ADAPTER.encode(rounded)
    }

    /** The generic body with its type, keys and values scanned as free text. Unknown fields are not copied. */
    private fun scrubbedGeneric(bytes: ByteArray, tally: Tally): ByteArray {
        val body = GenericEvent.ADAPTER.decode(bytes)
        val fields = LinkedHashMap<String, String>()
        for ((key, value) in body.fields) fields[freeText(key, tally)] = freeText(value, tally)
        return GenericEvent.ADAPTER.encode(GenericEvent(type = freeText(body.type, tally), fields = fields))
    }

    // ---- SIM manager check -------------------------------------------------------------------

    /**
     * The nesting depth of [value], where [depth] is the depth of [value] itself. The count stops just
     * above [MAX_DEPTH], so a very deep value does not use a deep call stack.
     */
    private fun depthOf(value: JsonValue, depth: Int): Int {
        if (depth > MAX_DEPTH) return depth
        val children = when (value) {
            is JsonObject -> value.fields.values
            is JsonArray -> value.items
            else -> return depth
        }
        var deepest = depth
        for (child in children) {
            deepest = maxOf(deepest, depthOf(child, depth + 1))
            if (deepest > MAX_DEPTH) break
        }
        return deepest
    }

    private fun holdsSimManagerData(data: JsonObject): Boolean =
        data.fields.any { (key, value) -> holdsMarker(key, value) }

    /**
     * True for SIM manager data at any depth: a flag field ([SIM_MANAGER_FLAGS], set by the store for
     * raw frames that carry SIM manager or SIM card content) that is true, 1, "true" or "1", or a
     * string with the
     * marker. The depth is checked before, so this walk is bounded.
     */
    private fun holdsMarker(key: String, value: JsonValue): Boolean = when (value) {
        is JsonString -> stringHoldsMarker(key, value.value)
        is JsonObject -> value.fields.any { (k, v) -> holdsMarker(k, v) }
        is JsonArray -> value.items.any { holdsMarker(key, it) }
        is JsonBool -> value.value && key in SIM_MANAGER_FLAGS
        is JsonInt -> value.value != 0L && key in SIM_MANAGER_FLAGS
        JsonNull -> false
    }

    private fun stringHoldsMarker(key: String, text: String): Boolean {
        if (text.contains(SIM_MANAGER_MARKER, ignoreCase = true)) return true
        // A flag written as text: "1" or "true" in any letter case.
        if (key in SIM_MANAGER_FLAGS) {
            val flag = text.trim()
            if (flag == "1" || flag.equals("true", ignoreCase = true)) return true
        }
        // Text with escapes left after the last round is masked whole in both profiles instead.
        if (TextScrubber.percentDecoded(text).contains(SIM_MANAGER_MARKER, ignoreCase = true)) return true
        if (key.endsWith(HEX_SUFFIX)) {
            val bytes = ByteHex.decode(text) ?: return false
            if (String(bytes, Charsets.ISO_8859_1).contains(SIM_MANAGER_MARKER, ignoreCase = true)) return true
            // UTF-16 text from an even and an odd byte.
            val shifted = if (bytes.isEmpty()) bytes else bytes.copyOfRange(1, bytes.size)
            return listOf(bytes, shifted).any { view ->
                String(view, Charsets.UTF_16LE).contains(SIM_MANAGER_MARKER, ignoreCase = true) ||
                    String(view, Charsets.UTF_16BE).contains(SIM_MANAGER_MARKER, ignoreCase = true)
            }
        }
        return false
    }

    // ---- Walk --------------------------------------------------------------------------------

    // The walk below is recursive. The depth check in [redact] bounds it.

    private fun redactObject(type: String, path: String, value: JsonObject, tally: Tally): JsonObject {
        val tileKeys = value.fields.keys.filter { RedactionSchema.kindOf(type, child(path, it)) == FieldKind.TILE_INDEX }
        val tiles = if (tileKeys.isEmpty()) emptyMap() else coarsenTiles(value, tileKeys, tally)
        // The output keeps the key order of the input.
        val out = LinkedHashMap<String, JsonValue>(value.fields.size)
        for ((key, field) in value.fields) {
            out[key] = tiles[key] ?: redactField(type, child(path, key), key, field, tally)
        }
        return JsonObject(out)
    }

    private fun redactField(type: String, path: String, key: String, value: JsonValue, tally: Tally): JsonValue =
        when (RedactionSchema.kindOf(type, path)) {
            FieldKind.KEEP -> keepTree(value, tally)
            FieldKind.TEXT -> textTree(value, tally)
            FieldKind.HEX -> hexField(value, tally)
            FieldKind.COORDINATE_E7 -> coordinate(value, tally)
            FieldKind.PLACE_KEY -> placeKey(value, tally)
            FieldKind.CELL_KEY -> cellKey(value, tally)
            // Tile indices are handled with their siblings. One that reaches this point has no group.
            FieldKind.TILE_INDEX -> if (value == JsonNull) JsonNull else nulled(tally)
            null -> when (value) {
                is JsonObject -> redactObject(type, path, value, tally)
                is JsonArray -> JsonArray(value.items.map { redactField(type, "$path[]", key, it, tally) })
                else -> unknownLeaf(key, value, tally)
            }
        }

    /** Structure: only own identifiers are replaced. */
    private fun keepTree(value: JsonValue, tally: Tally): JsonValue = when (value) {
        is JsonString -> JsonString(own(value.value, tally))
        is JsonInt -> ownNumber(value, tally)
        is JsonObject -> JsonObject(value.fields.mapValues { (_, v) -> keepTree(v, tally) })
        is JsonArray -> JsonArray(value.items.map { keepTree(it, tally) })
        is JsonBool, JsonNull -> value
    }

    /** Free text: own identifiers and the pattern rules. Integers below it are structure. */
    private fun textTree(value: JsonValue, tally: Tally): JsonValue = when (value) {
        is JsonString -> JsonString(freeText(value.value, tally))
        is JsonInt -> ownNumber(value, tally)
        is JsonObject -> JsonObject(value.fields.mapValues { (_, v) -> textTree(v, tally) })
        is JsonArray -> JsonArray(value.items.map { textTree(it, tally) })
        is JsonBool, JsonNull -> value
    }

    /** A field that the schema does not know. */
    private fun unknownLeaf(key: String, value: JsonValue, tally: Tally): JsonValue = when (value) {
        is JsonString -> if (key.endsWith(HEX_SUFFIX) && ByteHex.decode(value.value) != null) {
            hexField(value, tally)
        } else {
            JsonString(freeText(value.value, tally))
        }
        is JsonInt -> {
            val own = matcher.matchNumber(value.value)
            when {
                own != null -> {
                    tally.masked++
                    JsonString(own.mask)
                }
                value.value >= UNKNOWN_INT_LIMIT || value.value <= -UNKNOWN_INT_LIMIT -> {
                    tally.masked++
                    JsonString(TextScrubber.tailMask(value.value.toString().trimStart('-')))
                }
                else -> value
            }
        }
        is JsonBool, JsonNull -> value
        // Containers are walked by the caller and never reach this point.
        is JsonObject, is JsonArray -> masked(tally)
    }

    // ---- Leaf rules --------------------------------------------------------------------------

    private fun own(text: String, tally: Tally): String {
        val (decoded, complete) = TextScrubber.decode(text)
        if (!complete) {
            tally.masked++
            return MASK
        }
        if (matcher.isEmpty) return text
        if (decoded != text) {
            val redacted = matcher.redactText(decoded)
            if (redacted != decoded) {
                tally.masked++
                return redacted
            }
        }
        val redacted = matcher.redactText(text)
        if (redacted != text) tally.masked++
        return redacted
    }

    /** Text with escapes left after the last decode round is masked whole: it could hide anything. */
    private fun freeText(text: String, tally: Tally): String {
        val (decoded, complete) = TextScrubber.decode(text)
        if (!complete) {
            tally.masked++
            return MASK
        }
        if (decoded != text) {
            val redacted = TextScrubber.scrub(matcher.redactText(decoded))
            if (redacted != decoded) {
                tally.masked++
                return redacted
            }
        }
        val redacted = TextScrubber.scrub(matcher.redactText(text))
        if (redacted != text) tally.masked++
        return redacted
    }

    private fun ownNumber(value: JsonInt, tally: Tally): JsonValue {
        val own = matcher.matchNumber(value.value) ?: return value
        tally.masked++
        return JsonString(own.mask)
    }

    /**
     * A `_hex` field. Text that is not valid hex is scanned as free text: it is not what it says.
     * Without own identifiers the bytes cannot be searched, so the field becomes null.
     */
    private fun hexField(value: JsonValue, tally: Tally): JsonValue {
        if (value == JsonNull) return JsonNull
        if (value !is JsonString) return nulled(tally)
        val bytes = ByteHex.decode(value.value) ?: return JsonString(freeText(value.value, tally))
        if (ownIdentifiersUnknown) {
            tally.nulledByteFields++
            return nulled(tally)
        }
        val byteHits = matcher.redactBytes(bytes) + matcher.redactByteText(bytes)
        val (hex, nibbleHits) = matcher.redactHexNibbles(ChainHash.toHex(bytes))
        tally.masked += byteHits + nibbleHits
        return JsonString(hex)
    }

    private fun coordinate(value: JsonValue, tally: Tally): JsonValue {
        if (value == JsonNull) return JsonNull
        val e7 = (value as? JsonInt)?.value
        if (e7 == null || e7 > MAX_E7 || e7 < -MAX_E7) return nulled(tally)
        val rounded = roundE7(e7)
        if (rounded != e7) tally.rounded++
        return JsonInt(rounded)
    }

    /**
     * A cell key. Own identifiers are replaced first. The cell ID of a key with a global ID is then
     * masked like a long number in text: the mask and its last 2 digits, the same as the masked
     * cluster of a finding. The network type, the PLMN and the area code stay, because a verdict
     * and the summary need them and they do not name one cell. A key without a global ID
     * (`lte:local:<arfcn>:<pci>`) names no cell and stays. Text that is not a cell key goes through
     * the free-text rules. A value that is not a string is structure.
     */
    private fun cellKey(value: JsonValue, tally: Tally): JsonValue {
        if (value !is JsonString) return keepTree(value, tally)
        val text = own(value.value, tally)
        val match = GLOBAL_CELL_KEY.matchEntire(text)
        if (match != null) {
            tally.masked++
            val id = match.groupValues[2]
            // A cell ID of 2 digits or fewer would show in full behind the last-2-digits mask.
            val shown = if (id.length <= CELL_ID_TAIL) MASK else TextScrubber.tailMask(id)
            return JsonString(match.groupValues[1] + shown)
        }
        if (LOCAL_CELL_KEY.matches(text)) return JsonString(text)
        return JsonString(freeText(text, tally))
    }

    private fun placeKey(value: JsonValue, tally: Tally): JsonValue {
        if (value == JsonNull) return JsonNull
        val text = (value as? JsonString)?.value ?: return nulled(tally)
        val pair = coordinatePair(text)
        return if (pair != null) {
            tally.rounded++
            JsonString(pair)
        } else {
            masked(tally)
        }
    }

    /**
     * Makes each tile group of [obj] coarser. A group is the three keys `<stem>_z`, `<stem>_x` and
     * `<stem>_y`. A tile above zoom [MAX_TILE_ZOOM] (tiles smaller than 0.01 degree) moves up to that
     * zoom. A group that is not complete or not a valid tile becomes null in all its keys.
     */
    private fun coarsenTiles(obj: JsonObject, keys: List<String>, tally: Tally): Map<String, JsonValue> {
        val out = LinkedHashMap<String, JsonValue>()
        val groups = keys.groupBy { key -> TILE_SUFFIXES.firstOrNull { key.endsWith(it) }?.let { key.dropLast(it.length) } }
        for ((stem, members) in groups) {
            if (stem == null) {
                for (key in members) out[key] = if (obj.fields[key] == JsonNull) JsonNull else nulled(tally)
                continue
            }
            val zKey = stem + "_z"
            val xKey = stem + "_x"
            val yKey = stem + "_y"
            val values = listOf(zKey, xKey, yKey).map { obj.fields[it] }
            if (values.all { it == JsonNull }) {
                for (key in members) out[key] = JsonNull
                continue
            }
            val z = (values[0] as? JsonInt)?.value
            val x = (values[1] as? JsonInt)?.value
            val y = (values[2] as? JsonInt)?.value
            val valid = members.size == TILE_SUFFIXES.size && z != null && x != null && y != null &&
                z in 0..MAX_ZOOM && x >= 0 && y >= 0 && x < (1L shl z.toInt()) && y < (1L shl z.toInt())
            if (!valid) {
                for (key in members) out[key] = if (obj.fields[key] == JsonNull) JsonNull else nulled(tally)
                continue
            }
            if (z > MAX_TILE_ZOOM) {
                val shift = (z - MAX_TILE_ZOOM).toInt()
                out[zKey] = JsonInt(MAX_TILE_ZOOM)
                out[xKey] = JsonInt(x shr shift)
                out[yKey] = JsonInt(y shr shift)
                tally.rounded++
            } else {
                out[zKey] = JsonInt(z)
                out[xKey] = JsonInt(x)
                out[yKey] = JsonInt(y)
            }
        }
        return out
    }

    private fun masked(tally: Tally): JsonValue {
        tally.masked++
        return JsonString(MASK)
    }

    private fun nulled(tally: Tally): JsonValue {
        tally.masked++
        return JsonNull
    }

    internal companion object {
        const val RAW_FILE: String = "raw_file"
        const val SIM_MANAGER_MARKER: String = "mmgsdi"

        /** The most digits of a cell ID that the mask would show in full. */
        private const val CELL_ID_TAIL = 2

        /** `<net>:<mcc>-<mnc>:<tac>:` and the cell ID, as in the cell key format of the core API. */
        private val GLOBAL_CELL_KEY = Regex("^([a-z_]+:[0-9]{3}-[0-9]{2,3}:[0-9]+:)([0-9]+)$")
        private val LOCAL_CELL_KEY = Regex("^[a-z_]+:local:[0-9]+:[0-9]+$")

        /**
         * Flag keys that mark SIM manager data. `identifier_bearing` is the store column of raw frames
         * that carry SIM manager or SIM card content. `mmgsdi` is accepted as a plain flag too.
         */
        val SIM_MANAGER_FLAGS: Set<String> = setOf("identifier_bearing", "mmgsdi")

        const val EVENT: String = "event"
        const val EVENT_TYPE: String = "type"
        const val PAYLOAD: String = "payload_hex"

        /** Body field numbers in the normalized event message (the `type` of an event record). */
        const val POSITION_OBSERVED: Long = 54L
        const val GENERIC_EVENT: Long = 99L

        /** 90 degrees times 10^7. */
        const val MAX_LAT_E7: Long = 900_000_000L

        /** About 0.01 degree of latitude in metres. */
        const val ROUNDED_ACCURACY_M: Int = 1_112
        const val HEX_SUFFIX: String = "_hex"

        /** A record nested deeper is dropped. The JSON parser of the chain allows less depth. */
        const val MAX_DEPTH: Int = 64

        /** An unknown integer with 6 or more digits can be an identifier. */
        const val UNKNOWN_INT_LIMIT: Long = 100_000L

        /** 180 degrees times 10^7. */
        const val MAX_E7: Long = 1_800_000_000L

        /** 0.01 degree times 10^7. */
        const val E7_STEP: Long = 100_000L

        /** At zoom 15 a tile is about 0.011 degree wide: the first zoom not finer than 0.01 degree. */
        const val MAX_TILE_ZOOM: Long = 15L
        const val MAX_ZOOM: Long = 30L
        val TILE_SUFFIXES: List<String> = listOf("_z", "_x", "_y")

        private val MAX_LAT = BigDecimal(90)
        private val MAX_LON = BigDecimal(180)
        private val PLAIN_DECIMAL = Regex("""[-+]?\d{1,3}(\.\d{1,40})?""")

        fun child(path: String, key: String): String = if (path.isEmpty()) key else "$path.$key"

        /** [e7] rounded half-even to a multiple of 0.01 degree. */
        fun roundE7(e7: Long): Long =
            BigDecimal.valueOf(e7).divide(BigDecimal.valueOf(E7_STEP), 0, RoundingMode.HALF_EVEN)
                .longValueExact() * E7_STEP

        /** "lat,lon" in plain decimal degrees rounded to 2 fraction digits, or null for any other text. */
        fun coordinatePair(text: String): String? {
            val parts = text.split(',')
            if (parts.size != 2) return null
            val lat = parts[0].trim().takeIf { PLAIN_DECIMAL.matches(it) }?.let { BigDecimal(it) } ?: return null
            val lon = parts[1].trim().takeIf { PLAIN_DECIMAL.matches(it) }?.let { BigDecimal(it) } ?: return null
            if (lat.abs() > MAX_LAT || lon.abs() > MAX_LON) return null
            fun round(v: BigDecimal) = v.setScale(2, RoundingMode.HALF_EVEN).toPlainString()
            return round(lat) + "," + round(lon)
        }
    }
}
