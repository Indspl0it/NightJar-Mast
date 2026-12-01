package dev.nightjar.mast.detection.analyzers.support

import com.squareup.wire.Message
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
 * The event fields that analyzer guards read, found in the generated contract messages.
 *
 * The app reads event fields with its own reader in the app module, which this module cannot see.
 * This reader follows the same rules, so a replay test checks a descriptor against the real
 * contract field names and types:
 *
 * - The schema has every event type name, with the type of each readable field path of its body.
 * - A proto enum at its unspecified value, a nullable field that is not set, an empty text and a
 *   message field read as unknown.
 * - Repeated, map and bytes fields are not readable.
 * - Nested messages are followed to at most [MAX_PATH] path parts.
 */
internal object ContractFields {
    /** The most parts a field path can have. */
    const val MAX_PATH: Int = 4

    private enum class Kind { BOOL, NUMBER, TEXT, ENUM, MESSAGE }

    private class FieldInfo(val field: Field, val kind: Kind, val type: Class<*>?)

    private val fieldsByClass = ConcurrentHashMap<Class<*>, Map<String, FieldInfo>>()

    private val NUMBER_TYPES: Set<Class<*>> = listOf(
        Int::class, Long::class, Short::class, Byte::class, Float::class, Double::class,
    ).flatMap { listOfNotNull(it.javaPrimitiveType, it.javaObjectType) }.toSet()

    /** Each event body field of [NormalizedEvent], with its descriptor event type name. */
    private val bodies: List<Pair<String, Field>> = findBodies()

    /** The guard schema of every event type. It has no context fields and no metrics. */
    val schema: MapGuardSchema by lazy {
        val byType = LinkedHashMap<String, Map<List<String>, GuardType>>()
        for (name in EventTypeNames.ALL) byType[name] = emptyMap()
        for ((name, field) in bodies) {
            val out = LinkedHashMap<List<String>, GuardType>()
            collectTypes(field.type, emptyList(), out)
            byType[name] = out
        }
        MapGuardSchema(eventFields = byType)
    }

    /** The value of [path] in the body of [event], with the rules above. */
    fun read(event: NormalizedEvent, path: List<String>): GuardValue {
        if (path.isEmpty() || path.size > MAX_PATH) return GuardValue.Unknown
        var current: Any = body(event) ?: return GuardValue.Unknown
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
        return GuardValue.Unknown
    }

    private fun body(event: NormalizedEvent): Any? = bodies.firstNotNullOfOrNull { (_, field) -> field.get(event) }

    private fun valueOf(info: FieldInfo, value: Any): GuardValue = when (info.kind) {
        Kind.BOOL -> (value as? Boolean)?.let { GuardValue.of(it) } ?: GuardValue.Unknown
        Kind.NUMBER -> GuardValue.ofNumber((value as? Number)?.toDouble())
        Kind.TEXT -> (value as? String)?.takeIf { it.isNotEmpty() }?.let { GuardValue.Text(it) } ?: GuardValue.Unknown
        Kind.ENUM -> {
            val constant = value as? Enum<*>
            val type = info.type
            if (constant == null || type == null) {
                GuardValue.Unknown
            } else {
                GuardValue.ofProtoEnum(constant.name, prefixOf(type))
            }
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
        return try {
            GuardType.Enum.fromProto(type.simpleName, prefixOf(type), names)
        } catch (_: IllegalArgumentException) {
            null
        }
    }

    private fun prefixOf(type: Class<*>): String = upperSnake(type.simpleName) + "_"

    private fun fieldsOf(type: Class<*>): Map<String, FieldInfo> = fieldsByClass.getOrPut(type) { scan(type) }

    private fun scan(type: Class<*>): Map<String, FieldInfo> {
        if (!Message::class.java.isAssignableFrom(type)) return emptyMap()
        val out = LinkedHashMap<String, FieldInfo>()
        for (field in type.declaredFields) {
            if (Modifier.isStatic(field.modifiers)) continue
            val wire = field.getAnnotation(WireField::class.java) ?: continue
            if (wire.label == WireField.Label.REPEATED || wire.label == WireField.Label.PACKED) continue
            if (wire.keyAdapter.isNotEmpty()) continue
            val kind = kindOf(field.type) ?: continue
            field.isAccessible = true
            // A contract name that is a Kotlin keyword has a changed Kotlin name. The annotation
            // keeps the contract name.
            val name = wire.declaredName.ifEmpty { field.name }
            val typeOfValue = field.type.takeIf { kind == Kind.ENUM || kind == Kind.MESSAGE }
            out[name] = FieldInfo(field, kind, typeOfValue)
        }
        return out
    }

    private fun kindOf(type: Class<*>): Kind? = when {
        type == Boolean::class.javaPrimitiveType || type == Boolean::class.javaObjectType -> Kind.BOOL
        type in NUMBER_TYPES -> Kind.NUMBER
        type == String::class.java -> Kind.TEXT
        type.isEnum -> Kind.ENUM
        Message::class.java.isAssignableFrom(type) -> Kind.MESSAGE
        else -> null
    }

    private fun findBodies(): List<Pair<String, Field>> {
        val known = EventTypeNames.ALL.toSet()
        val out = ArrayList<Pair<String, Field>>()
        for (field in NormalizedEvent::class.java.declaredFields) {
            if (Modifier.isStatic(field.modifiers)) continue
            if (field.getAnnotation(WireField::class.java) == null) continue
            if (!Message::class.java.isAssignableFrom(field.type)) continue
            val name = field.type.simpleName
            if (name !in known) continue
            field.isAccessible = true
            out += name to field
        }
        return out.sortedBy { it.first }
    }

    /** The upper snake case of a Pascal case name: `HandledBy` gives `HANDLED_BY`. */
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
