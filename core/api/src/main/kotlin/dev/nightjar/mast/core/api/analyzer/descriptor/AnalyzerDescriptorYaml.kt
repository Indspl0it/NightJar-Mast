package dev.nightjar.mast.core.api.analyzer.descriptor

import com.charleskorn.kaml.Yaml
import com.charleskorn.kaml.YamlConfiguration
import com.charleskorn.kaml.YamlException
import dev.nightjar.mast.core.api.feature.missingRequiredProperty
import kotlinx.serialization.SerializationException

/**
 * Reads and writes analyzer descriptor YAML.
 *
 * Unknown fields are errors. A missing required field is an error. After decoding,
 * [AnalyzerDescriptor.problems] must be empty, or [decode] throws.
 *
 * @since apiLevel 1
 */
public object AnalyzerDescriptorYaml {
    /**
     * The class path of the JSON Schema (2020-12) for analyzer descriptor YAML.
     *
     * @since apiLevel 1
     */
    public const val SCHEMA_RESOURCE: String = "/schema/analyzer-descriptor.schema.json"

    /**
     * The class path of the guard-expression grammar (EBNF).
     *
     * @since apiLevel 1
     */
    public const val GRAMMAR_RESOURCE: String = "/schema/guard-expr.ebnf"

    // Fields that keep their default value are left out of the output, so an absent optional
    // field is never written as null. The schema does not allow null for any field.
    private val yaml = Yaml(configuration = YamlConfiguration(strictMode = true, encodeDefaults = false))

    /**
     * Decodes one descriptor from [text] and checks it.
     *
     * @throws AnalyzerDescriptorException when the YAML is not a valid descriptor.
     * @since apiLevel 1
     */
    public fun decode(text: String): AnalyzerDescriptor {
        val descriptor = try {
            yaml.decodeFromString(AnalyzerDescriptor.serializer(), text)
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
                throw AnalyzerDescriptorException(
                    listOf(AnalyzerDescriptorProblem(path, "Required field \"$path\" is missing.")),
                    e,
                )
            }
            throw AnalyzerDescriptorException(
                listOf(AnalyzerDescriptorProblem(e.path.toHumanReadableString(), e.message.orEmpty())),
                e,
            )
        } catch (e: SerializationException) {
            throw AnalyzerDescriptorException(listOf(AnalyzerDescriptorProblem("", e.message.orEmpty())), e)
        } catch (e: IllegalArgumentException) {
            throw AnalyzerDescriptorException(listOf(AnalyzerDescriptorProblem("", e.message.orEmpty())), e)
        }
        val problems = descriptor.problems()
        if (problems.isNotEmpty()) throw AnalyzerDescriptorException(problems)
        return descriptor
    }

    /**
     * Encodes [descriptor] as YAML. [decode] reads the result back to an equal descriptor.
     *
     * @since apiLevel 1
     */
    public fun encode(descriptor: AnalyzerDescriptor): String =
        yaml.encodeToString(AnalyzerDescriptor.serializer(), descriptor)
}

/**
 * The YAML is not a valid analyzer descriptor or analyzer config file.
 *
 * @property problems Every problem found, each with the YAML path of its field.
 * @since apiLevel 1
 */
public class AnalyzerDescriptorException(
    public val problems: List<AnalyzerDescriptorProblem>,
    cause: Throwable? = null,
) : IllegalArgumentException(
    problems.joinToString(separator = " ") { problem ->
        if (problem.path.isEmpty()) problem.message else "${problem.path}: ${problem.message}"
    },
    cause,
)
