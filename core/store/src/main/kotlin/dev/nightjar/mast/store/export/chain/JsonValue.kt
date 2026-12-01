package dev.nightjar.mast.store.export.chain

/** Largest integer magnitude that a JSON number keeps exactly (2^53 - 1). */
const val MAX_SAFE_INTEGER: Long = 9_007_199_254_740_991L

/**
 * A small JSON value model for the export chain. It has no library dependency so the canonical
 * form stays under our control. Numbers are integers only: a value with a fraction must be scaled
 * to an integer by the caller (for example degrees times 100 for a rounded location).
 */
sealed interface JsonValue

/** The JSON value null. */
data object JsonNull : JsonValue

/** A JSON boolean. */
data class JsonBool(val value: Boolean) : JsonValue

/** An integer whose magnitude is at most [MAX_SAFE_INTEGER]. A larger value is a bug in the caller. */
data class JsonInt(val value: Long) : JsonValue {
    init {
        require(value in -MAX_SAFE_INTEGER..MAX_SAFE_INTEGER) { "Integer is outside the exact JSON range" }
    }
}

/** A JSON string. Lone surrogates are rejected when the string is written. */
data class JsonString(val value: String) : JsonValue

/** A JSON array. */
data class JsonArray(val items: List<JsonValue>) : JsonValue

/** A JSON object. The key order of the map does not matter: the canonical form sorts the keys. */
data class JsonObject(val fields: Map<String, JsonValue>) : JsonValue {
    constructor(vararg pairs: Pair<String, JsonValue>) : this(linkedMapOf(*pairs))
}
