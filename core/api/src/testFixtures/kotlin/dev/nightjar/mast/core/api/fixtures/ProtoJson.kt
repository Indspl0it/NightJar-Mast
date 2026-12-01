package dev.nightjar.mast.core.api.fixtures

import com.squareup.wire.Message
import com.squareup.wire.WireEnum
import com.squareup.wire.WireField
import okio.ByteString
import okio.ByteString.Companion.toByteString
import java.lang.reflect.Constructor
import java.lang.reflect.Field
import java.lang.reflect.InvocationTargetException
import java.util.Base64
import java.util.concurrent.ConcurrentHashMap

/**
 * Converts Wire protobuf messages to proto3 JSON and back.
 *
 * It reads the `@WireField` annotations of the generated classes, so it works for every contract
 * message without generated JSON code. It follows the proto3 JSON mapping:
 * - Field names are the lowerCamelCase JSON names. The reader also accepts the proto field names.
 * - 64-bit integers are strings. The reader also accepts numbers.
 * - Enums are value names. The reader also accepts numbers of known values.
 * - Bytes are standard base64. The reader also accepts the URL-safe alphabet.
 * - The writer leaves out fields that have their default value. The reader gives a missing field,
 *   or a field with JSON null, its default value.
 *
 * The reader is strict: an unknown field, an unknown enum value, a wrong JSON type, a number out
 * of range, two members of one oneof and messages nested deeper than [MAX_DEPTH] are errors.
 */
internal object ProtoJson {
    /** The deepest message nesting that the reader and the writer accept. */
    const val MAX_DEPTH: Int = 32

    /** Converts [message] to a proto3 JSON object. Throws [IllegalArgumentException] when it nests too deep. */
    fun encode(message: Message<*, *>): FixtureValue.Obj = encodeMessage(message, 1)

    /** Converts a proto3 JSON object to a message of [type]. Throws [ValueProblem] on bad input. */
    fun <M : Message<M, *>> decode(type: Class<M>, value: FixtureValue): M {
        @Suppress("UNCHECKED_CAST")
        return decodeMessage(type, value, "", 1) as M
    }

    // -----------------------------------------------------------------------------------------
    // Field metadata.

    private enum class Scalar { BOOL, INT32, UINT32, INT64, UINT64, FLOAT, DOUBLE, STRING, BYTES }

    private sealed interface Kind {
        data class Basic(val scalar: Scalar) : Kind
        data class EnumKind(val type: Class<*>) : Kind
        data class MessageKind(val type: Class<*>) : Kind
    }

    private class FieldMeta(
        val field: Field,
        val protoName: String,
        val jsonName: String,
        val kind: Kind,
        val keyKind: Kind?,
        val repeated: Boolean,
        val hasPresence: Boolean,
        val schemaIndex: Int,
    ) {
        val isMap: Boolean get() = keyKind != null
    }

    private class MessageMeta(val fields: List<FieldMeta>, val constructor: Constructor<*>) {
        val byName: Map<String, FieldMeta> = buildMap {
            for (f in fields) {
                put(f.jsonName, f)
                put(f.protoName, f)
            }
        }
    }

    private val cache = ConcurrentHashMap<Class<*>, MessageMeta>()

    private fun metaOf(type: Class<*>): MessageMeta = cache.getOrPut(type) { buildMeta(type) }

    private fun buildMeta(type: Class<*>): MessageMeta {
        val fields = type.declaredFields.mapNotNull { field ->
            val ann = field.getAnnotation(WireField::class.java) ?: return@mapNotNull null
            field.setAccessible(true)
            val protoName = ann.declaredName.ifEmpty { field.name }
            val label = ann.label
            FieldMeta(
                field = field,
                protoName = protoName,
                jsonName = ann.jsonName.ifEmpty { lowerCamel(protoName) },
                kind = kindOf(ann.adapter),
                keyKind = if (ann.keyAdapter.isEmpty()) null else kindOf(ann.keyAdapter),
                repeated = label == WireField.Label.REPEATED || label == WireField.Label.PACKED,
                hasPresence = label == WireField.Label.OPTIONAL || label == WireField.Label.ONE_OF ||
                    label == WireField.Label.REQUIRED,
                schemaIndex = ann.schemaIndex,
            )
        }.sortedBy { it.schemaIndex }
        val constructor = type.declaredConstructors.firstOrNull { c ->
            c.parameterCount == fields.size + 1 && c.parameterTypes.last() == ByteString::class.java
        } ?: throw IllegalStateException("No message constructor found for ${type.name}")
        constructor.setAccessible(true)
        return MessageMeta(fields, constructor)
    }

    private fun kindOf(adapter: String): Kind {
        val className = adapter.substringBefore('#')
        val member = adapter.substringAfter('#')
        if (className == "com.squareup.wire.ProtoAdapter") {
            val scalar = when (member) {
                "BOOL" -> Scalar.BOOL
                "INT32", "SINT32", "SFIXED32" -> Scalar.INT32
                "UINT32", "FIXED32" -> Scalar.UINT32
                "INT64", "SINT64", "SFIXED64" -> Scalar.INT64
                "UINT64", "FIXED64" -> Scalar.UINT64
                "FLOAT" -> Scalar.FLOAT
                "DOUBLE" -> Scalar.DOUBLE
                "STRING" -> Scalar.STRING
                "BYTES" -> Scalar.BYTES
                else -> throw IllegalStateException("Unsupported field adapter $adapter")
            }
            return Kind.Basic(scalar)
        }
        val type = Class.forName(className)
        return when {
            type.isEnum && WireEnum::class.java.isAssignableFrom(type) -> Kind.EnumKind(type)
            Message::class.java.isAssignableFrom(type) -> Kind.MessageKind(type)
            else -> throw IllegalStateException("Unsupported field adapter $adapter")
        }
    }

    private fun lowerCamel(name: String): String {
        val out = StringBuilder()
        var upper = false
        for (ch in name) {
            if (ch == '_') {
                upper = true
            } else {
                out.append(if (upper) ch.uppercaseChar() else ch)
                upper = false
            }
        }
        return out.toString()
    }

    // -----------------------------------------------------------------------------------------
    // Encoding.

    private fun isDefault(f: FieldMeta, value: Any?): Boolean {
        if (value == null) return true
        if (f.repeated) return (value as List<*>).isEmpty()
        if (f.isMap) return (value as Map<*, *>).isEmpty()
        if (f.hasPresence) return false
        return when (val kind = f.kind) {
            is Kind.MessageKind -> false
            is Kind.EnumKind -> (value as WireEnum).value == 0
            is Kind.Basic -> when (kind.scalar) {
                Scalar.BOOL -> value == false
                Scalar.INT32, Scalar.UINT32 -> value == 0
                Scalar.INT64, Scalar.UINT64 -> value == 0L
                Scalar.FLOAT -> (value as Float).let { it == 0f && 1f / it > 0 }
                Scalar.DOUBLE -> (value as Double).let { it == 0.0 && 1.0 / it > 0 }
                Scalar.STRING -> value == ""
                Scalar.BYTES -> (value as ByteString).size == 0
            }
        }
    }

    private fun encodeMessage(message: Message<*, *>, depth: Int): FixtureValue.Obj {
        require(depth <= MAX_DEPTH) { "Messages nest deeper than $MAX_DEPTH levels." }
        val meta = metaOf(message.javaClass)
        val out = LinkedHashMap<String, FixtureValue>()
        for (f in meta.fields) {
            val value = f.field.get(message) ?: continue
            if (isDefault(f, value)) continue
            out[f.jsonName] = encodeField(f, value, depth)
        }
        return FixtureValue.Obj(out)
    }

    private fun encodeField(f: FieldMeta, value: Any, depth: Int): FixtureValue {
        val keyKind = f.keyKind
        return when {
            f.repeated -> FixtureValue.Arr(
                (value as List<*>).mapNotNull { item -> item?.let { encodeSingle(f.kind, it, depth) } },
            )
            keyKind != null -> {
                val out = LinkedHashMap<String, FixtureValue>()
                for ((k, v) in value as Map<*, *>) {
                    if (k == null || v == null) continue
                    out[mapKeyText(keyKind, k)] = encodeSingle(f.kind, v, depth)
                }
                FixtureValue.Obj(out)
            }
            else -> encodeSingle(f.kind, value, depth)
        }
    }

    /** A map key as proto3 JSON writes it: the text of the key value, unsigned for unsigned types. */
    private fun mapKeyText(kind: Kind, key: Any): String {
        val scalar = (kind as? Kind.Basic)?.scalar ?: throw IllegalStateException("Unsupported map key type $kind")
        return when (scalar) {
            Scalar.UINT32 -> Integer.toUnsignedString(key as Int)
            Scalar.UINT64 -> java.lang.Long.toUnsignedString(key as Long)
            Scalar.STRING, Scalar.BOOL, Scalar.INT32, Scalar.INT64 -> key.toString()
            Scalar.FLOAT, Scalar.DOUBLE, Scalar.BYTES -> throw IllegalStateException("Unsupported map key type $scalar")
        }
    }

    private fun encodeSingle(kind: Kind, value: Any, depth: Int): FixtureValue = when (kind) {
        is Kind.MessageKind -> encodeMessage(value as Message<*, *>, depth + 1)
        is Kind.EnumKind -> FixtureValue.Str((value as Enum<*>).name)
        is Kind.Basic -> when (kind.scalar) {
            Scalar.BOOL -> FixtureValue.Bool(value as Boolean)
            Scalar.INT32 -> FixtureValue.Num((value as Int).toString())
            Scalar.UINT32 -> FixtureValue.Num(Integer.toUnsignedString(value as Int))
            Scalar.INT64 -> FixtureValue.Str((value as Long).toString())
            Scalar.UINT64 -> FixtureValue.Str(java.lang.Long.toUnsignedString(value as Long))
            Scalar.FLOAT -> floating((value as Float).toDouble(), value.toString())
            Scalar.DOUBLE -> floating(value as Double, value.toString())
            Scalar.STRING -> FixtureValue.Str(value as String)
            Scalar.BYTES -> FixtureValue.Str(Base64.getEncoder().encodeToString((value as ByteString).toByteArray()))
        }
    }

    private fun floating(value: Double, text: String): FixtureValue = when {
        value.isNaN() -> FixtureValue.Str("NaN")
        value == Double.POSITIVE_INFINITY -> FixtureValue.Str("Infinity")
        value == Double.NEGATIVE_INFINITY -> FixtureValue.Str("-Infinity")
        else -> FixtureValue.Num(text)
    }

    // -----------------------------------------------------------------------------------------
    // Decoding.

    private fun decodeMessage(type: Class<*>, value: FixtureValue, path: String, depth: Int): Any {
        if (depth > MAX_DEPTH) throw ValueProblem("${where(path)} nests messages deeper than $MAX_DEPTH levels")
        val obj = value as? FixtureValue.Obj ?: throw ValueProblem("${where(path)} must be a JSON object")
        val meta = metaOf(type)
        val seen = HashMap<FieldMeta, String>()
        val values = HashMap<FieldMeta, Any?>()
        for ((key, item) in obj.fields) {
            val f = meta.byName[key] ?: throw ValueProblem("unknown field \"${join(path, key)}\" in ${type.simpleName}")
            val earlier = seen.put(f, key)
            if (earlier != null) {
                throw ValueProblem("field \"${join(path, key)}\" is given twice (also as \"$earlier\")")
            }
            if (item != FixtureValue.Null) values[f] = decodeField(f, item, join(path, key), depth)
        }
        val args = arrayOfNulls<Any>(meta.fields.size + 1)
        meta.fields.forEachIndexed { i, f -> args[i] = if (f in values) values[f] else defaultOf(f) }
        args[meta.fields.size] = ByteString.EMPTY
        return try {
            meta.constructor.newInstance(*args)
        } catch (e: InvocationTargetException) {
            throw ValueProblem("${where(path)} is not a valid ${type.simpleName}: ${e.targetException.message}")
        }
    }

    private fun defaultOf(f: FieldMeta): Any? = when {
        f.repeated -> emptyList<Any>()
        f.isMap -> emptyMap<Any, Any>()
        f.hasPresence -> null
        else -> when (val kind = f.kind) {
            is Kind.MessageKind -> null
            is Kind.EnumKind -> kind.type.enumConstants.first { (it as WireEnum).value == 0 }
            is Kind.Basic -> when (kind.scalar) {
                Scalar.BOOL -> false
                Scalar.INT32, Scalar.UINT32 -> 0
                Scalar.INT64, Scalar.UINT64 -> 0L
                Scalar.FLOAT -> 0f
                Scalar.DOUBLE -> 0.0
                Scalar.STRING -> ""
                Scalar.BYTES -> ByteString.EMPTY
            }
        }
    }

    private fun decodeField(f: FieldMeta, value: FixtureValue, path: String, depth: Int): Any {
        val keyKind = f.keyKind
        return when {
            f.repeated -> {
                val arr = value as? FixtureValue.Arr ?: throw ValueProblem("\"$path\" must be a JSON array")
                arr.items.mapIndexed { i, item -> decodeSingle(f.kind, item, "$path[$i]", depth) }
            }
            keyKind != null -> {
                val obj = value as? FixtureValue.Obj ?: throw ValueProblem("\"$path\" must be a JSON object")
                val out = LinkedHashMap<Any, Any>()
                for ((k, v) in obj.fields) {
                    val key = decodeMapKey(keyKind, k, path)
                    // Two JSON keys can name one map key, for example "1" and "01" for an integer key.
                    if (out.put(key, decodeSingle(f.kind, v, "$path.$k", depth)) != null) {
                        throw ValueProblem("\"$path\" has the key \"$k\" twice")
                    }
                }
                out
            }
            else -> decodeSingle(f.kind, value, path, depth)
        }
    }

    private fun decodeMapKey(kind: Kind, key: String, path: String): Any {
        val scalar = (kind as? Kind.Basic)?.scalar ?: throw ValueProblem("\"$path\" has an unsupported key type")
        return when (scalar) {
            Scalar.STRING -> key
            Scalar.BOOL -> when (key) {
                "true" -> true
                "false" -> false
                else -> throw ValueProblem("\"$path\" has a key that is not true or false: \"$key\"")
            }
            else -> decodeScalar(scalar, FixtureValue.Str(key), "$path key")
        }
    }

    private fun decodeSingle(kind: Kind, value: FixtureValue, path: String, depth: Int): Any = when (kind) {
        is Kind.MessageKind -> decodeMessage(kind.type, value, path, depth + 1)
        is Kind.EnumKind -> decodeEnum(kind.type, value, path)
        is Kind.Basic -> decodeScalar(kind.scalar, value, path)
    }

    private fun decodeEnum(type: Class<*>, value: FixtureValue, path: String): Any {
        val constants = type.enumConstants
        val found = when (value) {
            is FixtureValue.Str -> constants.firstOrNull { (it as Enum<*>).name == value.value }
            is FixtureValue.Num -> value.asLong()?.let { n ->
                constants.firstOrNull { (it as WireEnum).value.toLong() == n }
            }
            else -> null
        }
        return found
            ?: throw ValueProblem("\"$path\" is not a value of ${type.simpleName}: ${FixtureJson.write(value)}")
    }

    private fun decodeScalar(scalar: Scalar, value: FixtureValue, path: String): Any {
        fun bad(): Nothing =
            throw ValueProblem("\"$path\" is not a valid ${scalar.name.lowercase()}: ${FixtureJson.write(value)}")
        val text = when (value) {
            is FixtureValue.Num -> value.text
            is FixtureValue.Str -> value.value
            else -> null
        }
        return when (scalar) {
            Scalar.BOOL -> (value as? FixtureValue.Bool)?.value ?: bad()
            Scalar.STRING -> (value as? FixtureValue.Str)?.value ?: bad()
            Scalar.BYTES -> {
                val s = (value as? FixtureValue.Str)?.value ?: bad()
                val decoder = if (s.contains('-') || s.contains('_')) Base64.getUrlDecoder() else Base64.getDecoder()
                val bytes = try {
                    decoder.decode(s)
                } catch (_: IllegalArgumentException) {
                    bad()
                }
                bytes.toByteString()
            }
            Scalar.INT32 -> text?.toIntOrNull() ?: bad()
            Scalar.UINT32 -> text?.toLongOrNull()?.takeIf { it in 0L..0xFFFF_FFFFL }?.toInt() ?: bad()
            Scalar.INT64 -> text?.toLongOrNull() ?: bad()
            Scalar.UINT64 -> text?.takeIf { it.isNotEmpty() && it.all { c -> c in '0'..'9' } }
                ?.toULongOrNull()?.toLong() ?: bad()
            Scalar.FLOAT -> special(text)?.toFloat() ?: text?.toFloatOrNull()?.takeIf { it.isFinite() } ?: bad()
            Scalar.DOUBLE -> special(text) ?: text?.toDoubleOrNull()?.takeIf { it.isFinite() } ?: bad()
        }
    }

    private fun special(text: String?): Double? = when (text) {
        "NaN" -> Double.NaN
        "Infinity" -> Double.POSITIVE_INFINITY
        "-Infinity" -> Double.NEGATIVE_INFINITY
        else -> null
    }

    private fun join(path: String, key: String): String = if (path.isEmpty()) key else "$path.$key"

    private fun where(path: String): String = if (path.isEmpty()) "the value" else "\"$path\""
}
