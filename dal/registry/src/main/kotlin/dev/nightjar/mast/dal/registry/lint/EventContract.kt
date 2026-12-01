package dev.nightjar.mast.dal.registry.lint

import com.squareup.wire.WireEnum
import com.squareup.wire.WireField
import nightjar.contract.v1.NormalizedEvent
import java.lang.reflect.Field
import java.lang.reflect.ParameterizedType
import java.lang.reflect.WildcardType

/** What the linter knows about the normalized event: its body types, their fields and enum values. */
public interface EventContract {
    /**
     * Returns the field names of the body message named [bodyType] (for example
     * `RegistrationState`), or null when [bodyType] is not a body type of the normalized event.
     */
    public fun fieldsOf(bodyType: String): Set<String>?

    /**
     * Returns the value names of the enum type of [field] in [bodyType] (for example
     * `NET_TYPE_NR_SA`), or null when the field is not an enum field or is unknown.
     */
    public fun enumValuesOf(bodyType: String, field: String): Set<String>?

    public companion object {
        /**
         * A contract from fixed tables: body type name to its field names, and
         * `"<bodyType>.<field>"` to the value names of an enum field.
         */
        public fun of(bodies: Map<String, Set<String>>, enums: Map<String, Set<String>> = emptyMap()): EventContract {
            val bodyCopy = bodies.mapValues { (_, fields) -> fields.toSet() }
            val enumCopy = enums.mapValues { (_, values) -> values.toSet() }
            return object : EventContract {
                override fun fieldsOf(bodyType: String): Set<String>? = bodyCopy[bodyType]

                override fun enumValuesOf(bodyType: String, field: String): Set<String>? = enumCopy["$bodyType.$field"]
            }
        }
    }
}

/**
 * The contract read from the generated protobuf classes: every case of the `body` oneof of
 * `NormalizedEvent`, keyed by the message name, with the proto field names of that message and the
 * value names of each enum field (single or repeated).
 *
 * Wire marks each generated field with [WireField]. The proto name is [WireField.declaredName]
 * when Wire had to rename the Kotlin property, and the property name otherwise. Wire enum
 * constants keep the proto value names.
 */
public object WireEventContract : EventContract {
    private const val BODY_ONEOF = "body"

    private class Body(val fields: Set<String>, val enums: Map<String, Set<String>>)

    private val bodies: Map<String, Body> by lazy(LazyThreadSafetyMode.PUBLICATION) { readBodies() }

    override fun fieldsOf(bodyType: String): Set<String>? = bodies[bodyType]?.fields

    override fun enumValuesOf(bodyType: String, field: String): Set<String>? = bodies[bodyType]?.enums?.get(field)

    /** Every body type name. Empty only if the generated classes have lost their annotations. */
    public val bodyTypes: Set<String> get() = bodies.keys

    private fun readBodies(): Map<String, Body> = NormalizedEvent::class.java.declaredFields
        .mapNotNull { field ->
            val wire = field.getAnnotation(WireField::class.java) ?: return@mapNotNull null
            if (wire.oneofName != BODY_ONEOF) return@mapNotNull null
            field.type.simpleName to readBody(field.type)
        }
        .toMap()

    private fun readBody(message: Class<*>): Body {
        val fields = HashSet<String>()
        val enums = HashMap<String, Set<String>>()
        message.declaredFields.forEach { field ->
            val wire = field.getAnnotation(WireField::class.java) ?: return@forEach
            val name = wire.declaredName.ifEmpty { field.name }
            fields += name
            enumValueNames(field)?.let { enums[name] = it }
        }
        return Body(fields, enums)
    }

    /** The constant names when the field type, or the element type of a list, is a Wire enum. */
    private fun enumValueNames(field: Field): Set<String>? {
        val type: Class<*> = when {
            field.type.isEnum -> field.type

            List::class.java.isAssignableFrom(field.type) -> {
                val argument = (field.genericType as? ParameterizedType)?.actualTypeArguments?.firstOrNull()
                val element = if (argument is WildcardType) argument.upperBounds.firstOrNull() else argument
                element as? Class<*> ?: return null
            }

            else -> return null
        }
        if (!type.isEnum || !WireEnum::class.java.isAssignableFrom(type)) return null
        return type.enumConstants.orEmpty().mapTo(HashSet()) { (it as Enum<*>).name }
    }
}
