package dev.nightjar.mast.core.api.feature

import kotlinx.serialization.KSerializer
import kotlinx.serialization.SerializationException
import kotlinx.serialization.Serializable
import kotlinx.serialization.descriptors.PrimitiveKind
import kotlinx.serialization.descriptors.nullable
import kotlinx.serialization.descriptors.PrimitiveSerialDescriptor
import kotlinx.serialization.descriptors.SerialDescriptor
import kotlinx.serialization.encoding.Decoder
import kotlinx.serialization.encoding.Encoder

/**
 * A reference to a string resource in the strings file of the module that owns the descriptor,
 * for example `@string/block_2g_title`.
 *
 * Descriptors never hold user-visible text. The screens resolve the [key] at run time.
 *
 * @property value The full reference, `@string/` followed by the key.
 * @since apiLevel 1
 */
@Serializable(with = StringRefSerializer::class)
@JvmInline
public value class StringRef(public val value: String) {
    init {
        require(PATTERN.matches(value)) { "Not a string reference: \"$value\"" }
    }

    /**
     * The resource key, without the `@string/` prefix.
     *
     * @since apiLevel 1
     */
    public val key: String
        get() = value.removePrefix(PREFIX)

    override fun toString(): String = value

    /** @since apiLevel 1 */
    public companion object {
        /**
         * The prefix of every reference.
         *
         * @since apiLevel 1
         */
        public const val PREFIX: String = "@string/"

        /**
         * The reference pattern: the prefix, then a lower-case key of letters, digits and underscores.
         *
         * @since apiLevel 1
         */
        public val PATTERN: Regex = Regex("^@string/[a-z][a-z0-9_]*$")
    }
}

/** Reads and writes a [StringRef] as a plain YAML string. */
internal object StringRefSerializer : KSerializer<StringRef> {
    override val descriptor: SerialDescriptor =
        PrimitiveSerialDescriptor("dev.nightjar.mast.core.api.feature.StringRef", PrimitiveKind.STRING)

    override fun serialize(encoder: Encoder, value: StringRef) {
        encoder.encodeString(value.value)
    }

    override fun deserialize(decoder: Decoder): StringRef {
        val text = decoder.decodeString()
        if (!StringRef.PATTERN.matches(text)) {
            throw SerializationException("Not a string reference: \"$text\". Use @string/<key>.")
        }
        return StringRef(text)
    }
}

/**
 * Reads and writes an optional [StringRef] field. The field can be absent, but an explicit YAML
 * null is an error, as in the schema. The model gives an absent field the value null, and the
 * encoder leaves a null field out, so [serialize] never receives null.
 */
internal object OptionalStringRefSerializer : KSerializer<StringRef?> {
    // A nullable descriptor makes the generated code call deserialize for a YAML null too, instead
    // of reading the null itself. deserialize then fails on the null, as the schema needs.
    override val descriptor: SerialDescriptor = StringRefSerializer.descriptor.nullable

    override fun serialize(encoder: Encoder, value: StringRef?) {
        if (value == null) {
            throw SerializationException("A null string reference is left out. It is never written as null.")
        }
        StringRefSerializer.serialize(encoder, value)
    }

    // Reads the string directly, without the null check, so a YAML null fails in the decoder.
    override fun deserialize(decoder: Decoder): StringRef = StringRefSerializer.deserialize(decoder)
}
