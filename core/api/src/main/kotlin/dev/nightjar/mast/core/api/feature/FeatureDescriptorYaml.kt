package dev.nightjar.mast.core.api.feature

import com.charleskorn.kaml.MissingRequiredPropertyException
import com.charleskorn.kaml.Yaml
import com.charleskorn.kaml.YamlConfiguration
import com.charleskorn.kaml.YamlException
import kotlinx.serialization.SerializationException

/**
 * Reads and writes feature descriptor YAML.
 *
 * Unknown fields are errors. A missing required field is an error. After decoding,
 * [FeatureDescriptor.problems] must be empty, or [decode] throws.
 *
 * @since apiLevel 1
 */
public object FeatureDescriptorYaml {
    /**
     * The class path of the JSON Schema (2020-12) for feature descriptor YAML.
     *
     * @since apiLevel 1
     */
    public const val SCHEMA_RESOURCE: String = "/schema/feature-descriptor.schema.json"

    // Fields that keep their default value are left out of the output, so an absent optional
    // field is never written as null. The schema does not allow null for any field.
    private val yaml = Yaml(configuration = YamlConfiguration(strictMode = true, encodeDefaults = false))

    /**
     * Decodes one descriptor from [text] and checks it.
     *
     * @throws FeatureDescriptorException when the YAML is not a valid descriptor.
     * @since apiLevel 1
     */
    public fun decode(text: String): FeatureDescriptor {
        val descriptor = try {
            yaml.decodeFromString(FeatureDescriptor.serializer(), text)
        } catch (e: YamlException) {
            // kaml wraps a missing field of a nested object in an InvalidPropertyValueException
            // whose path is the parent field only, so the cause chain is searched for the real one.
            val missing = e.missingRequiredProperty()
            if (missing != null) {
                val parent = missing.path.toHumanReadableString()
                val path = if (parent.isEmpty() || parent == "<root>") {
                    missing.propertyName
                } else {
                    "$parent.${missing.propertyName}"
                }
                throw FeatureDescriptorException(
                    listOf(FeatureDescriptorProblem(path, "Required field \"$path\" is missing.")),
                    e,
                )
            }
            throw FeatureDescriptorException(
                listOf(FeatureDescriptorProblem(e.path.toHumanReadableString(), e.message.orEmpty())),
                e,
            )
        } catch (e: SerializationException) {
            throw FeatureDescriptorException(listOf(FeatureDescriptorProblem("", e.message.orEmpty())), e)
        } catch (e: IllegalArgumentException) {
            throw FeatureDescriptorException(listOf(FeatureDescriptorProblem("", e.message.orEmpty())), e)
        }
        val problems = descriptor.problems()
        if (problems.isNotEmpty()) throw FeatureDescriptorException(problems)
        return descriptor
    }

    /**
     * Encodes [descriptor] as YAML. [decode] reads the result back to an equal descriptor.
     *
     * @since apiLevel 1
     */
    public fun encode(descriptor: FeatureDescriptor): String =
        yaml.encodeToString(FeatureDescriptor.serializer(), descriptor)
}

/** The longest cause chain that [missingRequiredProperty] searches. A cause loop cannot hang it. */
private const val MAX_CAUSE_DEPTH = 16

/**
 * Returns the [MissingRequiredPropertyException] in this exception or its causes, or null when
 * there is none. At most [MAX_CAUSE_DEPTH] exceptions are checked.
 */
internal fun Throwable.missingRequiredProperty(): MissingRequiredPropertyException? =
    generateSequence(this) { it.cause }
        .take(MAX_CAUSE_DEPTH)
        .filterIsInstance<MissingRequiredPropertyException>()
        .firstOrNull()

/**
 * The YAML is not a valid feature descriptor.
 *
 * @property problems Every problem found, each with the YAML path of its field.
 * @since apiLevel 1
 */
public class FeatureDescriptorException(
    public val problems: List<FeatureDescriptorProblem>,
    cause: Throwable? = null,
) : IllegalArgumentException(
    problems.joinToString(separator = " ") { problem ->
        if (problem.path.isEmpty()) problem.message else "${problem.path}: ${problem.message}"
    },
    cause,
)
