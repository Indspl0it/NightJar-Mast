package dev.nightjar.mast.core.api.feature

import dev.nightjar.mast.dal.api.capability.CapabilityId
import dev.nightjar.mast.dal.api.capability.CapabilityRequirement
import kotlinx.serialization.KSerializer
import kotlinx.serialization.SerializationException
import kotlinx.serialization.Serializable
import kotlinx.serialization.descriptors.SerialDescriptor
import kotlinx.serialization.encoding.Decoder
import kotlinx.serialization.encoding.Encoder

/** The YAML shape of `requires`: `{ all: [id, ...], any: [id, ...] }`. Both lists are optional. */
@Serializable
private class CapabilityRequirementSurrogate(
    val all: List<String> = emptyList(),
    val any: List<String> = emptyList(),
)

/**
 * Reads and writes the device layer [CapabilityRequirement] in descriptor YAML.
 * The device layer API has no serialization, so this module supplies the format.
 */
internal object CapabilityRequirementSerializer : KSerializer<CapabilityRequirement> {
    override val descriptor: SerialDescriptor = CapabilityRequirementSurrogate.serializer().descriptor

    override fun serialize(encoder: Encoder, value: CapabilityRequirement) {
        val surrogate = CapabilityRequirementSurrogate(
            all = value.all.map { it.value }.sorted(),
            any = value.any.map { it.value }.sorted(),
        )
        encoder.encodeSerializableValue(CapabilityRequirementSurrogate.serializer(), surrogate)
    }

    override fun deserialize(decoder: Decoder): CapabilityRequirement {
        val surrogate = decoder.decodeSerializableValue(CapabilityRequirementSurrogate.serializer())
        return CapabilityRequirement(
            all = surrogate.all.mapTo(LinkedHashSet()) { toCapabilityId(it) },
            any = surrogate.any.mapTo(LinkedHashSet()) { toCapabilityId(it) },
        )
    }

    private fun toCapabilityId(text: String): CapabilityId =
        CapabilityId.parseOrNull(text) ?: throw SerializationException("Not a capability ID: \"$text\"")
}
