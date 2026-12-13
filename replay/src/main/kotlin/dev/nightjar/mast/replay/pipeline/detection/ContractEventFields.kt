package dev.nightjar.mast.replay.pipeline.detection

import com.squareup.wire.Message
import com.squareup.wire.WireEnum
import com.squareup.wire.WireField
import dev.nightjar.mast.core.api.analyzer.descriptor.EventTypeNames
import dev.nightjar.mast.detection.dsl.GuardType
import dev.nightjar.mast.detection.dsl.GuardValue
import dev.nightjar.mast.detection.dsl.MapGuardSchema
import nightjar.contract.v1.CellKey
import nightjar.contract.v1.NormalizedEvent
import java.lang.reflect.Field
import java.lang.reflect.Modifier
import java.util.concurrent.ConcurrentHashMap

/**
 * The event fields that analyzer guards can read, taken from the contract messages.
 *
 * The guard language reads an event field by its contract field name, for example
 * `event.identity_type` or `event.cell.mcc`. This class finds those fields in the generated
 * message classes once, by their Wire field annotation, and then:
 *
 * - [schema] gives the guard compiler the type of each field path of each event type.
 * - [read] gives the value of one field path of one event at run time.
 *
 * Rules, so that an unknown value never reads as a known one:
 *
 * - A proto enum at its unspecified value, a nullable field that is not set, an empty text and a
 *   message field that is not set all read as unknown.
 * - Repeated fields, map fields and bytes fields are not readable (not in the schema).
 * - Nested messages are followed to at most [MAX_PATH] path parts, which also stops a message that
 *   contains itself.
 * - Reflection that fails reads as unknown and never throws.
 *
 * The release build shrinks the app but does not rename classes. The enum prefixes come from the
 * constant names ([protoEnumPrefix]), never from a class name, because a release build can change
 * the simple name of a nested class. The contract message classes still need these keep rules (the
 * app rules file has them), or every field reads as unknown and every descriptor that names a field
 * is rejected:
 *
 * ```
 * -keepattributes RuntimeVisibleAnnotations,InnerClasses
 * -keep class nightjar.contract.v1.** extends com.squareup.wire.Message {
 *     @com.squareup.wire.WireField <fields>;
 * }
 * -keep enum nightjar.contract.v1.** { *; }
 * ```
 *
 * They keep the message class names (event type names), the annotated field names and their
 * annotations (field paths), and the enum class and constant names (enum values and prefixes).
 */
class ContractEventFields {

    private enum class Kind { BOOL, NUMBER, TEXT, ENUM, MESSAGE }

    private class FieldInfo(
        val field: Field,
        val kind: Kind,
        /** The enum class for [Kind.ENUM], the message class for [Kind.MESSAGE], else null. */
        val type: Class<*>?,
    )

    // Message class to its readable fields by contract field name. Filled on first use per class.
    private val fieldsByClass = ConcurrentHashMap<Class<*>, Map<String, FieldInfo>>()

    // Enum class to the prefix of its constants. Filled on first use per class.
    private val prefixByEnum = ConcurrentHashMap<Class<*>, String>()

    /** Each event body field of [NormalizedEvent], with its descriptor event type name. */
    private val bodies: List<Pair<String, Field>> = findBodies()

    /** The event type names of the bodies that were found. */
    val eventTypes: Set<String> = bodies.mapTo(LinkedHashSet()) { it.first }

    /**
     * The guard schema: every descriptor event type name, with the type of each readable field
     * path. An event type whose body message was not found still is a known type with no fields.
     *
     * @param metrics the baseline metric names that the guard functions may name.
     * @param contextFields the type of each `ctx.` field path.
     */
    fun schema(metrics: Set<String>, contextFields: Map<List<String>, GuardType> = emptyMap()): MapGuardSchema {
        val byType = LinkedHashMap<String, Map<List<String>, GuardType>>()
        for (name in EventTypeNames.ALL) byType[name] = emptyMap()
        for ((name, field) in bodies) {
            byType[name] = messageTypes(field.type)
        }
        return MapGuardSchema(eventFields = byType, contextFields = contextFields, metrics = metrics)
    }

    /**
     * The type of each readable field path inside messages of class [type]. A cell key field is
     * also a tower (for `homePlmn`).
     */
    fun messageTypes(type: Class<*>): Map<List<String>, GuardType> {
        val out = LinkedHashMap<List<String>, GuardType>()
        collectTypes(type, emptyList(), out)
        return out
    }

    /**
     * The value of [path] in the body of [event], or unknown when the event has no body, the path
     * is not a readable field, or the value is not set.
     */
    fun read(event: NormalizedEvent, path: List<String>): GuardValue {
        val body = body(event) ?: return GuardValue.Unknown
        return readFrom(body, path)
    }

    /** The message at [path] in the body of [event] (for a tower field), or null when not set. */
    fun messageAt(event: NormalizedEvent, path: List<String>): Any? {
        val body = body(event) ?: return null
        return messageFrom(body, path)
    }

    /** The message at [path] inside [root], or null when the path is not a set message field. */
    fun messageFrom(root: Any, path: List<String>): Any? {
        if (path.size > MAX_PATH) return null
        return try {
            var current: Any = root
            for (part in path) {
                val info = fieldsOf(current.javaClass)[part] ?: return null
                if (info.kind != Kind.MESSAGE) return null
                current = info.field.get(current) ?: return null
            }
            current
        } catch (_: ReflectiveOperationException) {
            null
        } catch (_: RuntimeException) {
            null
        }
    }

    /** The guard type of a contract enum class, or null when it has no usable value. */
    fun enumTypeOf(type: Class<*>): GuardType.Enum? = if (type.isEnum) enumType(type) else null

    /** The guard value of a contract enum constant: unknown for its unspecified value. */
    fun enumValueOf(constant: Enum<*>): GuardValue =
        GuardValue.ofProtoEnum(constant.name, prefixOf(constant.declaringJavaClass))

    /**
     * The value of [path] inside the contract message [root], with the rules of [read].
     */
    fun readFrom(root: Any, path: List<String>): GuardValue {
        if (path.isEmpty() || path.size > MAX_PATH) return GuardValue.Unknown
        return try {
            var current: Any = root
            for ((index, part) in path.withIndex()) {
                val info = fieldsOf(current.javaClass)[part] ?: return GuardValue.Unknown
                val value = info.field.get(current) ?: return GuardValue.Unknown
                val last = index == path.lastIndex
                if (info.kind == Kind.MESSAGE) {
                    if (last) return GuardValue.Unknown
                    current = value
                    continue
                }
                if (!last) return GuardValue.Unknown
                return valueOf(info, value)
            }
            GuardValue.Unknown
        } catch (_: ReflectiveOperationException) {
            GuardValue.Unknown
        } catch (_: RuntimeException) {
            GuardValue.Unknown
        }
    }

    /** The body message of [event], or null when it has none this app knows. */
    fun body(event: NormalizedEvent): Any? {
        for ((_, field) in bodies) {
            val value = try {
                field.get(event)
            } catch (_: ReflectiveOperationException) {
                null
            } catch (_: RuntimeException) {
                null
            }
            if (value != null) return value
        }
        return null
    }

    private fun valueOf(info: FieldInfo, value: Any): GuardValue = when (info.kind) {
        Kind.BOOL -> (value as? Boolean)?.let { GuardValue.of(it) } ?: GuardValue.Unknown
        Kind.NUMBER -> GuardValue.ofNumber((value as? Number)?.toDouble())
        Kind.TEXT -> (value as? String)?.takeIf { it.isNotEmpty() }?.let { GuardValue.Text(it) } ?: GuardValue.Unknown
        Kind.ENUM -> {
            val constant = value as? Enum<*>
            val type = info.type
            if (constant == null || type == null) GuardValue.Unknown else GuardValue.ofProtoEnum(constant.name, prefixOf(type))
        }
        Kind.MESSAGE -> GuardValue.Unknown
    }

    private fun collectTypes(type: Class<*>, prefix: List<String>, out: MutableMap<List<String>, GuardType>) {
        for ((name, info) in fieldsOf(type)) {
            val path = prefix + name
            when (info.kind) {
                Kind.BOOL -> out[path] = GuardType.Bool
                Kind.NUMBER -> out[path] = GuardType.Number
                Kind.TEXT -> out[path] = GuardType.Text
                Kind.ENUM -> info.type?.let { enumType(it) }?.let { out[path] = it }
                Kind.MESSAGE -> {
                    if (info.type == CellKey::class.java) out[path] = GuardType.Tower
                    if (path.size < MAX_PATH) info.type?.let { collectTypes(it, path, out) }
                }
            }
        }
    }

    private fun enumType(type: Class<*>): GuardType.Enum? {
        val names = type.enumConstants?.mapNotNull { (it as? Enum<*>)?.name } ?: return null
        // The enum type refuses a value set it cannot use, for example one with only the
        // unspecified value. That field is then left out of the schema.
        return try {
            GuardType.Enum.fromProto(enumName(type), prefixOf(type), names)
        } catch (_: IllegalArgumentException) {
            null
        }
    }

    private fun prefixOf(type: Class<*>): String = prefixByEnum.getOrPut(type) { protoEnumPrefix(type) }

    private fun fieldsOf(type: Class<*>): Map<String, FieldInfo> = fieldsByClass.getOrPut(type) { scan(type) }

    private fun scan(type: Class<*>): Map<String, FieldInfo> {
        if (!Message::class.java.isAssignableFrom(type)) return emptyMap()
        val out = LinkedHashMap<String, FieldInfo>()
        val fields = try {
            type.declaredFields
        } catch (_: RuntimeException) {
            return emptyMap()
        } catch (_: LinkageError) {
            return emptyMap()
        }
        for (field in fields) {
            if (Modifier.isStatic(field.modifiers)) continue
            val wire = field.getAnnotation(WireField::class.java) ?: continue
            if (wire.label == WireField.Label.REPEATED || wire.label == WireField.Label.PACKED) continue
            if (wire.keyAdapter.isNotEmpty()) continue
            val (kind, kindType) = kindOf(field.type) ?: continue
            if (!makeReadable(field)) continue
            // A field whose contract name is a Kotlin keyword has a changed Kotlin name, for
            // example protected_. The annotation keeps the contract name.
            val name = wire.declaredName.ifEmpty { field.name }
            out[name] = FieldInfo(field, kind, kindType)
        }
        return out
    }

    private fun makeReadable(field: Field): Boolean = try {
        field.setAccessible(true)
        true
    } catch (_: RuntimeException) {
        false
    }

    private fun kindOf(type: Class<*>): Pair<Kind, Class<*>?>? = when {
        type == Boolean::class.javaPrimitiveType || type == Boolean::class.javaObjectType -> Kind.BOOL to null
        type in NUMBER_TYPES -> Kind.NUMBER to null
        type == String::class.java -> Kind.TEXT to null
        type.isEnum -> Kind.ENUM to type
        Message::class.java.isAssignableFrom(type) -> Kind.MESSAGE to type
        else -> null
    }

    private fun findBodies(): List<Pair<String, Field>> {
        val known = EventTypeNames.ALL.toSet()
        val fields = try {
            NormalizedEvent::class.java.declaredFields
        } catch (_: RuntimeException) {
            return emptyList()
        }
        val out = ArrayList<Pair<String, Field>>()
        for (field in fields) {
            if (Modifier.isStatic(field.modifiers)) continue
            if (field.getAnnotation(WireField::class.java) == null) continue
            val type = field.type
            if (!Message::class.java.isAssignableFrom(type)) continue
            val name = type.simpleName
            if (name !in known) continue
            if (!makeReadable(field)) continue
            out += name to field
        }
        return out.sortedBy { it.first }
    }

    companion object {
        /** The most parts a field path can have. */
        const val MAX_PATH: Int = 4

        private val NUMBER_TYPES: Set<Class<*>> = listOf(
            Int::class, Long::class, Short::class, Byte::class, Float::class, Double::class,
        ).flatMap { listOfNotNull(it.javaPrimitiveType, it.javaObjectType) }.toSet()

        /**
         * The value prefix of the contract enum class [type], with its trailing underscore, for
         * example `PROCEDURE_` for `NasProcedureObserved.Procedure`.
         *
         * The prefix comes from the constant names, which are data of the contract: the class name
         * is not. A release build can change what `Class.simpleName` gives: without the inner class
         * attribute, the simple name of a nested enum is `NasProcedureObserved$Procedure`. A prefix
         * made from that name matches no constant, so every short value name in a descriptor was
         * unknown and the descriptor was rejected. In order:
         *
         * 1. The zero value of the enum (Wire value 0) named `<PREFIX>UNSPECIFIED`: its `<PREFIX>`.
         * 2. The upper snake case of the enum name, when every constant starts with it.
         * 3. The longest common start of all constant names, cut after its last underscore.
         * 4. No prefix: the names stay whole.
         */
        fun protoEnumPrefix(type: Class<*>): String {
            val constants = try {
                type.enumConstants?.filterIsInstance<Enum<*>>().orEmpty()
            } catch (_: RuntimeException) {
                emptyList()
            }
            val zero = constants.firstOrNull { (it as? WireEnum)?.value == 0 }?.name
            return prefixOfNames(constants.map { it.name }, zero, upperSnake(enumName(type)) + "_")
        }

        /**
         * The value prefix of the enum constants [names], with the rules of [protoEnumPrefix].
         * [zeroName] is the name of the zero value, or null. [namePrefix] is the prefix made from
         * the enum name; it is used only when every constant starts with it.
         */
        fun prefixOfNames(names: List<String>, zeroName: String?, namePrefix: String?): String {
            if (zeroName != null && zeroName.endsWith(UNSPECIFIED) && zeroName.length > UNSPECIFIED.length) {
                val prefix = zeroName.removeSuffix(UNSPECIFIED)
                if (prefix.endsWith('_')) return prefix
            }
            if (!namePrefix.isNullOrEmpty() && names.isNotEmpty() &&
                names.all { it.startsWith(namePrefix) && it.length > namePrefix.length }
            ) {
                return namePrefix
            }
            if (names.size < 2) return ""
            var common = names.first()
            for (name in names) common = common.commonPrefixWith(name)
            val cut = common.lastIndexOf('_')
            if (cut <= 0) return ""
            val prefix = common.substring(0, cut + 1)
            return if (names.all { it.length > prefix.length }) prefix else ""
        }

        /**
         * The name of the enum class [type] for the guard type and its messages, for example
         * `Procedure`. A nested class can show its outer class name and a `$` in a release build;
         * the part after the last `$` is the same in both builds.
         */
        fun enumName(type: Class<*>): String = type.name.substringAfterLast('.').substringAfterLast('$')

        private const val UNSPECIFIED = "UNSPECIFIED"

        /**
         * The upper snake case of a Pascal case name, as the contract names enum constants:
         * `HandledBy` gives `HANDLED_BY`, `CipherAlg` gives `CIPHER_ALG`.
         */
        fun upperSnake(name: String): String {
            val out = StringBuilder(name.length + 8)
            for ((i, c) in name.withIndex()) {
                if (c.isUpperCase() && i > 0) {
                    val before = name[i - 1]
                    val after = name.getOrNull(i + 1)
                    val wordStart = before.isLowerCase() || before.isDigit() ||
                        (before.isUpperCase() && after != null && after.isLowerCase())
                    if (wordStart) out.append('_')
                }
                out.append(c.uppercaseChar())
            }
            return out.toString()
        }
    }
}
