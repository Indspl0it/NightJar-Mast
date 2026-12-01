package dev.nightjar.mast.store.export.chain

import java.security.MessageDigest

/** The format label that seeds the first link of every chain. */
const val EXPORT_FORMAT = "nightjar-export/1"

/** The record types an export may hold. Retired types are not in this set and never get written. */
val RECORD_TYPES: Set<String> = setOf(
    "incident", "finding", "event", "cell", "sample", "paging",
    "gap", "restart", "journal", "download", "arrival", "raw_frame", "raw_file",
)

/** One line of `records.jsonl`. [prev] and [hash] are lower-case hex of 32-byte SHA-256 values. */
data class ChainRecord(
    val index: Long,
    val type: String,
    val ts: Long,
    val data: JsonObject,
    val prev: String,
    val hash: String,
) {
    /** The record without its hash. The hash covers the canonical text of this object. */
    fun withoutHash(): JsonObject = JsonObject(
        "i" to JsonInt(index),
        "type" to JsonString(type),
        "ts" to JsonInt(ts),
        "data" to data,
        "prev" to JsonString(prev),
    )

    /** The full record, hash included. */
    fun toJson(): JsonObject = JsonObject(withoutHash().fields + ("hash" to JsonString(hash)))

    /** The canonical line for `records.jsonl`, without a line break. */
    fun toLine(): String = Jcs.serialize(toJson())
}

/** Shared hash helpers for the builder and the verifier. */
object ChainHash {
    /** SHA-256 of [bytes]. */
    fun sha256(bytes: ByteArray): ByteArray = MessageDigest.getInstance("SHA-256").digest(bytes)

    /** Lower-case hex of [bytes]. */
    fun toHex(bytes: ByteArray): String {
        val out = StringBuilder(bytes.size * 2)
        for (b in bytes) {
            out.append(HEX[(b.toInt() shr 4) and 0xF]).append(HEX[b.toInt() and 0xF])
        }
        return out.toString()
    }

    /** The bytes of a 64-character lower-case hex text, or null if the text has another form. */
    fun fromHex(text: String): ByteArray? {
        if (text.length != 64) return null
        val out = ByteArray(32)
        for (i in 0 until 32) {
            val hi = HEX.indexOf(text[i * 2])
            val lo = HEX.indexOf(text[i * 2 + 1])
            if (hi < 0 || lo < 0) return null
            out[i] = ((hi shl 4) or lo).toByte()
        }
        return out
    }

    /** The first `prev`: SHA-256 of the format label followed by the UTF-8 bytes of the manifest nonce. */
    fun genesis(nonce: String): ByteArray =
        sha256(EXPORT_FORMAT.toByteArray(Charsets.UTF_8) + nonce.toByteArray(Charsets.UTF_8))

    /** The link hash: SHA-256 of the previous hash bytes followed by the canonical record text without its hash. */
    fun link(prevBytes: ByteArray, recordWithoutHash: JsonObject): ByteArray =
        sha256(prevBytes + Jcs.serializeToBytes(recordWithoutHash))

    private const val HEX = "0123456789abcdef"
}

/**
 * Builds the chain one record at a time. It is not thread safe: one writer owns it.
 *
 * @param nonce the value that goes into the manifest field `nonce`.
 */
class ChainBuilder(nonce: String) {
    private var nextIndex = 0L
    private var prevBytes: ByteArray = ChainHash.genesis(nonce)

    /** Number of records added so far. */
    val count: Long get() = nextIndex

    /** Hex of the last hash, or of the first `prev` while the chain is empty. This is `chain_head` in the manifest. */
    val head: String get() = ChainHash.toHex(prevBytes)

    /** Adds one record. Throws [IllegalArgumentException] for a type outside [RECORD_TYPES]. */
    fun append(type: String, ts: Long, data: JsonObject): ChainRecord {
        require(type in RECORD_TYPES) { "Unknown record type" }
        val unsigned = ChainRecord(nextIndex, type, ts, data, ChainHash.toHex(prevBytes), "")
        val hash = ChainHash.link(prevBytes, unsigned.withoutHash())
        prevBytes = hash
        nextIndex++
        return unsigned.copy(hash = ChainHash.toHex(hash))
    }
}

/** Why a chain check failed. */
enum class BrokenReason {
    NOT_JSON,
    NOT_CANONICAL,
    BAD_FIELDS,
    WRONG_INDEX,
    UNKNOWN_TYPE,
    WRONG_PREV,
    WRONG_HASH,
    RAW_FILE_MISSING,
    RAW_FILE_HASH,
    HEAD_MISMATCH,
    COUNT_MISMATCH,
    RAW_FILE_PATH,
    RAW_FILE_UNLISTED,
}

/** The outcome of a chain check. */
sealed interface ChainVerification {
    /** Every record is intact. [head] is the last hash, or the first `prev` for an empty chain. */
    data class Ok(val recordCount: Int, val head: String) : ChainVerification

    /** The record at [index] is the first one that fails. For the manifest, count and unlisted raw file reasons it is the record count. */
    data class Broken(val index: Int, val reason: BrokenReason) : ChainVerification
}

/** The files that the bundle holds under `raw/`, as the verifier sees them. */
interface BundleRawFiles {
    /** Every file path under `raw/`, relative to the bundle root, such as `raw/frames-0001.bin`. */
    val paths: Set<String>

    /** The bytes of the file at [path], or null when it is absent. */
    fun read(path: String): ByteArray?
}

/** A bundle with no raw files. */
object NoRawFiles : BundleRawFiles {
    override val paths: Set<String> = emptySet()
    override fun read(path: String): ByteArray? = null
}

/** Checks `records.jsonl` lines with the same algorithm as the `verify_chain.py` script. */
object ChainVerifier {
    private val FIELDS = setOf("i", "type", "ts", "data", "prev", "hash")
    private const val RAW_PREFIX = "raw/"

    /**
     * A path is safe when it is relative to the bundle root, sits under `raw/`, and has no empty,
     * `.` or `..` segment, no backslash, no colon and no NUL.
     */
    internal fun isSafeRawPath(path: String): Boolean {
        if (!path.startsWith(RAW_PREFIX) || path.length == RAW_PREFIX.length) return false
        if (path.any { it.code == 92 || it == ':' || it.code == 0 }) return false
        return path.split('/').none { it.isEmpty() || it == "." || it == ".." }
    }

    /**
     * Every argument is required, so a caller cannot skip a check.
     *
     * @param lines the lines of `records.jsonl`, without line breaks.
     * @param nonce the manifest `nonce`.
     * @param expectedHead the manifest `chain_head`.
     * @param expectedCount the manifest record count.
     * @param rawFiles the files under `raw/` in the bundle. Each one needs a `raw_file` record, and each
     *   record needs its file with a matching SHA-256.
     */
    fun verify(
        lines: List<String>,
        nonce: String,
        expectedHead: String,
        expectedCount: Int,
        rawFiles: BundleRawFiles,
    ): ChainVerification {
        var prevBytes = ChainHash.genesis(nonce)
        val listed = mutableSetOf<String>()
        for ((position, line) in lines.withIndex()) {
            when (val checked = checkLine(line, position, prevBytes, rawFiles, listed)) {
                is Checked.Fail -> return ChainVerification.Broken(position, checked.reason)
                is Checked.Pass -> prevBytes = checked.hash
            }
        }
        if (lines.size != expectedCount) {
            return ChainVerification.Broken(lines.size, BrokenReason.COUNT_MISMATCH)
        }
        val head = ChainHash.toHex(prevBytes)
        if (expectedHead != head) {
            return ChainVerification.Broken(lines.size, BrokenReason.HEAD_MISMATCH)
        }
        if (!listed.containsAll(rawFiles.paths)) {
            return ChainVerification.Broken(lines.size, BrokenReason.RAW_FILE_UNLISTED)
        }
        return ChainVerification.Ok(lines.size, head)
    }

    private sealed interface Checked {
        class Pass(val hash: ByteArray) : Checked
        class Fail(val reason: BrokenReason) : Checked
    }

    private fun checkLine(
        line: String,
        position: Int,
        prevBytes: ByteArray,
        rawFiles: BundleRawFiles,
        listed: MutableSet<String>,
    ): Checked {
        val parsed = try {
            JsonParser.parse(line)
        } catch (e: JsonParseException) {
            return Checked.Fail(BrokenReason.NOT_JSON)
        }
        if (parsed !is JsonObject) return Checked.Fail(BrokenReason.BAD_FIELDS)
        if (Jcs.serialize(parsed) != line) return Checked.Fail(BrokenReason.NOT_CANONICAL)

        val fields = parsed.fields
        if (fields.keys != FIELDS) return Checked.Fail(BrokenReason.BAD_FIELDS)
        val index = fields["i"] as? JsonInt
        val type = fields["type"] as? JsonString
        val ts = fields["ts"] as? JsonInt
        val data = fields["data"] as? JsonObject
        val prev = fields["prev"] as? JsonString
        val hash = fields["hash"] as? JsonString
        if (index == null || type == null || ts == null || data == null || prev == null || hash == null) {
            return Checked.Fail(BrokenReason.BAD_FIELDS)
        }
        val prevText = ChainHash.fromHex(prev.value)
        val hashText = ChainHash.fromHex(hash.value)
        if (prevText == null || hashText == null) return Checked.Fail(BrokenReason.BAD_FIELDS)

        if (index.value != position.toLong()) return Checked.Fail(BrokenReason.WRONG_INDEX)
        if (type.value !in RECORD_TYPES) return Checked.Fail(BrokenReason.UNKNOWN_TYPE)
        if (!prevText.contentEquals(prevBytes)) return Checked.Fail(BrokenReason.WRONG_PREV)

        val expected = ChainHash.link(prevBytes, JsonObject(fields - "hash"))
        if (!expected.contentEquals(hashText)) return Checked.Fail(BrokenReason.WRONG_HASH)

        if (type.value == "raw_file") {
            val path = (data.fields["path"] as? JsonString)?.value
            val sha = (data.fields["sha256"] as? JsonString)?.value
            if (path == null || sha == null) return Checked.Fail(BrokenReason.BAD_FIELDS)
            if (!isSafeRawPath(path) || !listed.add(path)) return Checked.Fail(BrokenReason.RAW_FILE_PATH)
            if (path !in rawFiles.paths) return Checked.Fail(BrokenReason.RAW_FILE_MISSING)
            val bytes = rawFiles.read(path) ?: return Checked.Fail(BrokenReason.RAW_FILE_MISSING)
            if (ChainHash.toHex(ChainHash.sha256(bytes)) != sha) return Checked.Fail(BrokenReason.RAW_FILE_HASH)
        }
        return Checked.Pass(hashText)
    }
}
