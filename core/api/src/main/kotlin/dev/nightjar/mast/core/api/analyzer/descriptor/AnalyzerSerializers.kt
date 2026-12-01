package dev.nightjar.mast.core.api.analyzer.descriptor

import dev.nightjar.mast.core.api.model.detection.IncidentType
import dev.nightjar.mast.core.api.model.detection.SignalClass
import dev.nightjar.mast.dal.api.capability.CapabilityId
import dev.nightjar.mast.dal.api.capability.InstallLevel
import kotlinx.serialization.KSerializer
import kotlinx.serialization.SerializationException
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.descriptors.PrimitiveKind
import kotlinx.serialization.descriptors.PrimitiveSerialDescriptor
import kotlinx.serialization.descriptors.SerialDescriptor
import kotlinx.serialization.descriptors.nullable
import kotlinx.serialization.encoding.Decoder
import kotlinx.serialization.encoding.Encoder

/** Reads and writes a device layer [CapabilityId] as a plain YAML string. */
internal object CapabilityIdSerializer : KSerializer<CapabilityId> {
    override val descriptor: SerialDescriptor =
        PrimitiveSerialDescriptor("dev.nightjar.mast.core.api.analyzer.descriptor.CapabilityId", PrimitiveKind.STRING)

    override fun serialize(encoder: Encoder, value: CapabilityId) {
        encoder.encodeString(value.value)
    }

    override fun deserialize(decoder: Decoder): CapabilityId {
        val text = decoder.decodeString()
        return CapabilityId.parseOrNull(text) ?: throw SerializationException("Not a capability ID: \"$text\"")
    }
}

/**
 * Reads and writes an enum as its upper-case Kotlin name, for enums of other packages that have
 * no serializer of their own.
 */
internal class EnumNameSerializer<E : Enum<E>>(serialName: String, private val values: List<E>) : KSerializer<E> {
    override val descriptor: SerialDescriptor = PrimitiveSerialDescriptor(serialName, PrimitiveKind.STRING)

    override fun serialize(encoder: Encoder, value: E) {
        encoder.encodeString(value.name)
    }

    override fun deserialize(decoder: Decoder): E {
        val text = decoder.decodeString()
        return values.firstOrNull { it.name == text }
            ?: throw SerializationException(
                "\"$text\" is not allowed. Use one of: ${values.joinToString(separator = ", ") { it.name }}.",
            )
    }
}

/**
 * Reads and writes an optional field. The field can be absent, but an explicit YAML null is an
 * error, as in the schema. The model gives an absent field the value null, and the encoder leaves
 * a null field out, so [serialize] never receives null.
 */
internal abstract class PresentOrAbsentSerializer<T : Any>(private val inner: KSerializer<T>) : KSerializer<T?> {
    // A nullable descriptor makes the generated code call deserialize for a YAML null too, instead
    // of reading the null itself. deserialize then fails on the null, as the schema needs.
    override val descriptor: SerialDescriptor
        get() = inner.descriptor.nullable

    override fun serialize(encoder: Encoder, value: T?) {
        if (value == null) {
            throw SerializationException("A null field is left out. It is never written as null.")
        }
        inner.serialize(encoder, value)
    }

    // Calls the inner serializer directly, without the null check, so a YAML null fails in the decoder.
    override fun deserialize(decoder: Decoder): T = inner.deserialize(decoder)
}

internal object OptionalStringSerializer : PresentOrAbsentSerializer<String>(String.serializer())

internal object OptionalDoubleSerializer : PresentOrAbsentSerializer<Double>(Double.serializer())

internal object OptionalRateTestSerializer : PresentOrAbsentSerializer<RateTest>(RateTest.serializer())

internal object OptionalEmitSerializer : PresentOrAbsentSerializer<Emit>(Emit.serializer())

internal object OptionalSignalClassSerializer : PresentOrAbsentSerializer<SignalClass>(
    EnumNameSerializer("dev.nightjar.mast.core.api.analyzer.descriptor.SignalClass", SignalClass.entries),
)

internal object OptionalIncidentTypeSerializer : PresentOrAbsentSerializer<IncidentType>(
    EnumNameSerializer("dev.nightjar.mast.core.api.analyzer.descriptor.IncidentType", IncidentType.entries),
)

internal object OptionalInstallLevelSerializer : PresentOrAbsentSerializer<InstallLevel>(
    EnumNameSerializer("dev.nightjar.mast.core.api.analyzer.descriptor.InstallLevel", InstallLevel.entries),
)
