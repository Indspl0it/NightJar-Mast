package dev.nightjar.mast.dal.registry.lint

/**
 * One file for the linter: its [name] (for example `devices/example-phone.json`) and its raw UTF-8
 * [bytes]. The linter checks the encoding, so pass the file bytes as they are.
 */
public class LintSource(public val name: String, public val bytes: ByteArray) {
    /** A source from text, for tests and for text that is already decoded. */
    public constructor(name: String, text: String) : this(name, text.encodeToByteArray())

    override fun toString(): String = "LintSource($name, ${bytes.size} bytes)"
}

/** The check that found a problem. The user interface can map each rule to a translated text. */
public enum class LintRule {
    /** The file is not valid JSON or UTF-8, or it is over a parser limit (size, depth, string, number). */
    JSON_SYNTAX,

    /** An object has the same key two or more times. */
    DUPLICATE_KEY,

    /** A member that a check needs is missing or has the wrong JSON type. */
    MISSING_OR_WRONG_TYPE,

    /** Two input files have the same name. */
    DUPLICATE_FILE,

    /** The profile id is not valid, or it is not the file name without `.json`. */
    PROFILE_ID,

    /** Two profiles have the same profile id. */
    DUPLICATE_PROFILE_ID,

    /** An `nv_allowlist` entry is incomplete, has a value that is not allowed, or repeats a path. */
    NV_ALLOWLIST_ENTRY,

    /** The `qdb.f3_map` id names no F3 map, or names a map that has lint errors. */
    F3_MAP_MISSING,

    /** The main database digest of the profile is not in the `qdb_match` list of its F3 map. */
    F3_MAP_DIGEST_MISMATCH,

    /** A database GUID is not 32 hexadecimal characters, or two entries have the same GUID. */
    QDB_GUID,

    /** The database list does not have exactly one entry with the role main. */
    QDB_MAIN_ROLE,

    /** A SHA-256 digest is not 64 hexadecimal characters. */
    SHA256_FORMAT,

    /** A mask range has its first value after its last value. */
    MASK_RANGE,

    /**
     * An `unsupported_capabilities` entry is not an object with an `id` and a `reason`, has a capability
     * ID that is not valid, has a reason that is not allowed, or repeats a capability ID.
     */
    UNSUPPORTED_CAPABILITY,

    /** The match blocks of two profiles can select the same phone with equal priority. */
    OVERLAPPING_MATCH,

    /** The map id is not valid. */
    MAP_ID,

    /** Two F3 maps have the same map id. */
    DUPLICATE_MAP_ID,

    /** Two rules in one F3 map have the same id. */
    DUPLICATE_RULE_ID,

    /** A rule does not have exactly one of `emit` and `enrich`. */
    EMIT_OR_ENRICH,

    /** `emit.type` is not a body type of the normalized event. */
    UNKNOWN_EVENT_TYPE,

    /** An `emit.fields` or `enrich.fields` key is not a field of the event body type. */
    UNKNOWN_EVENT_FIELD,

    /** `enrich.of` names no rule with `emit` in the same map. */
    ENRICH_TARGET,

    /** `schemaVersion` or `version` is missing or out of range. */
    FILE_VERSION,

    /** A rule member (`file`, `pattern`, `verified`, `args`, `values`, `within_ms`) is missing or not valid. */
    RULE_SHAPE,

    /** `values` or an `{"arg": ...}` field value names an argument that `args` does not declare. */
    ARG_REFERENCE,

    /** An enum field has a value that is not a value name of its enum. */
    UNKNOWN_ENUM_VALUE,
}

/**
 * One linter error. [file] is the source name, [pointer] is a JSON Pointer (RFC 6901) into that
 * file. The root pointer is the empty string. A pointer to a missing member names the place where
 * the member must be.
 */
public data class LintError(val file: String, val pointer: String, val rule: LintRule, val message: String) {
    /** The location as a URI fragment, for example `devices/example-phone.json#/qdb/f3_map`. */
    val location: String get() = "$file#$pointer"

    override fun toString(): String = "$location: $message"
}

/** The result of one linter run over a set of profiles and F3 maps. */
public data class LintReport(
    /** Every error, sorted by file, then pointer, then message. */
    val errors: List<LintError>,
    /** Names of every input file, profiles first, in input order. */
    val files: List<String>,
) {
    /** True when no file has an error. */
    val isClean: Boolean get() = errors.isEmpty()

    /** The errors of [file]. Empty when the file passes. */
    public fun errorsFor(file: String): List<LintError> = errors.filter { it.file == file }

    /** True when [file] was linted and has no error. A file that was not an input is not accepted. */
    public fun isAccepted(file: String): Boolean = file in files && errors.none { it.file == file }

    /** The input files that have no error, in input order. A runtime loader uses only these. */
    val acceptedFiles: List<String> get() {
        val rejected = errors.mapTo(HashSet()) { it.file }
        return files.filter { it !in rejected }
    }
}
