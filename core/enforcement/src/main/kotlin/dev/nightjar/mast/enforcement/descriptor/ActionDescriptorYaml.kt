package dev.nightjar.mast.enforcement.descriptor

import com.charleskorn.kaml.AnchorsAndAliases
import com.charleskorn.kaml.MissingRequiredPropertyException
import com.charleskorn.kaml.Yaml
import com.charleskorn.kaml.YamlConfiguration
import com.charleskorn.kaml.YamlException
import kotlinx.serialization.SerializationException

/**
 * Reads action descriptor YAML.
 *
 * The reader is strict: an unknown field, a missing required field, a wrong type and an unknown
 * enum value are errors. YAML anchors and aliases are refused before any expansion, so a small
 * file cannot expand into a huge tree. After decoding, [ActionDescriptor.problems] must be empty.
 */
object ActionDescriptorYaml {
    /** The asset path of the JSON Schema (2020-12) for action descriptor YAML. */
    const val SCHEMA_ASSET: String = "actions/schema.json"

    private val yaml = Yaml(
        configuration = YamlConfiguration(
            strictMode = true,
            encodeDefaults = false,
            anchorsAndAliases = AnchorsAndAliases.Forbidden,
        ),
    )

    /**
     * Decodes one descriptor from [text] and checks it.
     *
     * @throws ActionDescriptorException when the YAML is not a valid descriptor.
     */
    fun decode(text: String): ActionDescriptor {
        val descriptor = try {
            yaml.decodeFromString(ActionDescriptor.serializer(), text)
        } catch (e: YamlException) {
            throw ActionDescriptorException(listOf(problemOf(e)), e)
        } catch (e: SerializationException) {
            throw ActionDescriptorException(listOf(DescriptorProblem("", e.message.orEmpty())), e)
        } catch (e: IllegalArgumentException) {
            throw ActionDescriptorException(listOf(DescriptorProblem("", e.message.orEmpty())), e)
        }
        val problems = descriptor.problems()
        if (problems.isNotEmpty()) throw ActionDescriptorException(problems)
        return descriptor
    }

    /** Encodes [descriptor]. [decode] reads the result back to an equal descriptor. */
    fun encode(descriptor: ActionDescriptor): String = yaml.encodeToString(ActionDescriptor.serializer(), descriptor)

    private fun problemOf(e: YamlException): DescriptorProblem {
        // The YAML library wraps a missing field of a nested object in an exception whose path is
        // the parent field only, so the cause chain is searched for the real one.
        val missing = generateSequence<Throwable>(e) { it.cause }
            .take(MAX_CAUSE_DEPTH)
            .filterIsInstance<MissingRequiredPropertyException>()
            .firstOrNull()
        if (missing != null) {
            val parent = missing.path.toHumanReadableString()
            val path = if (parent.isEmpty() || parent == ROOT) missing.propertyName else "$parent.${missing.propertyName}"
            return DescriptorProblem(path, "Required field \"$path\" is missing.")
        }
        val path = e.path.toHumanReadableString().let { if (it == ROOT) "" else it }
        return DescriptorProblem(path, e.message.orEmpty())
    }

    private const val ROOT = "<root>"

    /** The longest cause chain that is searched. A cause loop cannot hang the search. */
    private const val MAX_CAUSE_DEPTH = 16
}

/**
 * The YAML is not a valid action descriptor.
 *
 * @property problems Every problem found, each with the YAML path of its field. Never empty.
 */
class ActionDescriptorException(
    val problems: List<DescriptorProblem>,
    cause: Throwable? = null,
) : IllegalArgumentException(problems.joinToString(separator = " "), cause)
