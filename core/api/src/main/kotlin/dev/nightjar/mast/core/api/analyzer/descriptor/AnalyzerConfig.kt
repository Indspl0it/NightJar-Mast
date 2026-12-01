package dev.nightjar.mast.core.api.analyzer.descriptor

import com.charleskorn.kaml.Yaml
import com.charleskorn.kaml.YamlException
import com.charleskorn.kaml.YamlMap
import com.charleskorn.kaml.YamlNode
import com.charleskorn.kaml.YamlScalar
import dev.nightjar.mast.core.api.feature.FeatureDescriptor
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/**
 * The kind of an analyzer config file. Config files hold settings that analyzers share. They are
 * not analyzers, and discovery never treats them as analyzers.
 *
 * @property yamlName The value of the `kind` field.
 * @since apiLevel 1
 */
@Serializable
public enum class AnalyzerConfigKind(public val yamlName: String) {
    /** Settings of the incident correlator. @since apiLevel 1 */
    @SerialName("correlation_config")
    CORRELATION_CONFIG("correlation_config"),

    /** Settings of the learned baselines. @since apiLevel 1 */
    @SerialName("baseline_config")
    BASELINE_CONFIG("baseline_config"),

    /** Settings of the context gates. @since apiLevel 1 */
    @SerialName("gate_config")
    GATE_CONFIG("gate_config"),

    /** Settings of the descriptor lint checks. @since apiLevel 1 */
    @SerialName("lint_config")
    LINT_CONFIG("lint_config"),

    /** Settings of the second-SIM witness. @since apiLevel 1 */
    @SerialName("witness_config")
    WITNESS_CONFIG("witness_config"),

    /** Settings of the on-device model layer. @since apiLevel 1 */
    @SerialName("ml")
    ML("ml"),
}

/**
 * The common fields of an analyzer config file. The file format is
 * `schema/analyzer-config.schema.json`. All other top-level keys are the settings of the kind.
 * The module that owns the kind reads and checks them.
 *
 * @property id A descriptive name in lower snake case, or null when the file gives none.
 * @property kind The kind of the file.
 * @property version The file version, 1 or more.
 * @property settingKeys The other top-level keys, in file order.
 * @since apiLevel 1
 */
public data class AnalyzerConfigHeader(
    public val id: String?,
    public val kind: AnalyzerConfigKind,
    public val version: Int,
    public val settingKeys: List<String>,
)

/**
 * Reads the common fields of analyzer config YAML.
 *
 * @since apiLevel 1
 */
public object AnalyzerConfigYaml {
    /**
     * The class path of the JSON Schema (2020-12) for analyzer config YAML.
     *
     * @since apiLevel 1
     */
    public const val SCHEMA_RESOURCE: String = "/schema/analyzer-config.schema.json"

    /**
     * The common top-level fields. `kind` and `version` are required, `id` is optional. Every other
     * top-level key is a setting of the kind.
     *
     * @since apiLevel 1
     */
    public val COMMON_FIELDS: List<String> = listOf("id", "kind", "version")

    /**
     * Reads and checks the common fields of one config file. The settings of the kind are not
     * checked here.
     *
     * @throws AnalyzerDescriptorException when the YAML is not a valid config file. Each problem
     *   names the YAML path of its field.
     * @since apiLevel 1
     */
    public fun readHeader(text: String): AnalyzerConfigHeader {
        val root = try {
            Yaml.default.parseToYamlNode(text)
        } catch (e: YamlException) {
            throw AnalyzerDescriptorException(
                listOf(AnalyzerDescriptorProblem(e.path.toHumanReadableString(), e.message.orEmpty())),
                e,
            )
        }
        if (root !is YamlMap) {
            throw AnalyzerDescriptorException(listOf(AnalyzerDescriptorProblem("", "A config file is a YAML map.")))
        }
        val problems = mutableListOf<AnalyzerDescriptorProblem>()
        val settingKeys = root.entries.keys.map { it.content }.filter { it !in COMMON_FIELDS }

        val id = if (field(root, "id") == null) null else requiredText(root, "id", problems)
        if (id != null) checkPluginId("id", id, problems)

        val kindText = requiredText(root, "kind", problems)
        val kind = kindText?.let { text ->
            AnalyzerConfigKind.entries.firstOrNull { it.yamlName == text }.also {
                if (it == null) {
                    val allowed = AnalyzerConfigKind.entries.joinToString(separator = ", ") { entry -> entry.yamlName }
                    problems += AnalyzerDescriptorProblem("kind", "\"$text\" is not a config kind. Use one of: $allowed.")
                }
            }
        }

        val versionText = requiredText(root, "version", problems)
        val version = versionText?.let { text ->
            text.toIntOrNull()?.takeIf { it >= 1 }.also {
                if (it == null) problems += AnalyzerDescriptorProblem("version", "The version must be a whole number, 1 or more.")
            }
        }

        if (problems.isNotEmpty() || kind == null || version == null) {
            throw AnalyzerDescriptorException(problems)
        }
        return AnalyzerConfigHeader(id, kind, version, settingKeys)
    }

    private fun field(root: YamlMap, key: String): YamlNode? =
        root.entries.entries.firstOrNull { it.key.content == key }?.value

    private fun requiredText(root: YamlMap, key: String, problems: MutableList<AnalyzerDescriptorProblem>): String? {
        return when (val node = field(root, key)) {
            null -> {
                problems += AnalyzerDescriptorProblem(key, "Required field \"$key\" is missing.")
                null
            }
            is YamlScalar -> node.content
            else -> {
                problems += AnalyzerDescriptorProblem(key, "\"$key\" must be a single value. Null, lists and maps are not allowed.")
                null
            }
        }
    }

    private fun checkPluginId(path: String, value: String, problems: MutableList<AnalyzerDescriptorProblem>) {
        if (!FeatureDescriptor.ID_PATTERN.matches(value)) {
            problems += AnalyzerDescriptorProblem(path, "\"$value\" is not lower snake case.")
        } else if (FeatureDescriptor.REQUIREMENT_NUMBER_PATTERN.containsMatchIn(value)) {
            problems += AnalyzerDescriptorProblem(path, "\"$value\" looks like a requirement number. Use a descriptive name.")
        }
    }
}

/**
 * Where analyzer files live in the assets of each module, and how discovery tells them apart.
 *
 * Discovery globs `analyzers/` (pattern [ANALYZER_GLOB]) in every module for analyzer
 * descriptors. Config files live in `analyzer-config/` and are never globbed as analyzers. There is
 * no central list of analyzers.
 *
 * @since apiLevel 1
 */
public object AnalyzerAssetPaths {
    /**
     * The asset folder of analyzer descriptors.
     *
     * @since apiLevel 1
     */
    public const val ANALYZER_DIR: String = "analyzers"

    /**
     * The asset folder of analyzer config files.
     *
     * @since apiLevel 1
     */
    public const val CONFIG_DIR: String = "analyzer-config"

    /**
     * The glob that finds analyzer descriptors, relative to the assets root.
     *
     * @since apiLevel 1
     */
    public const val ANALYZER_GLOB: String = "analyzers/*.yaml"

    /**
     * The glob that finds analyzer config files, relative to the assets root.
     *
     * @since apiLevel 1
     */
    public const val CONFIG_GLOB: String = "analyzer-config/*.yaml"

    /**
     * The pattern of a file name: the ID with dashes in place of underscores, then `.yaml`.
     *
     * @since apiLevel 1
     */
    public val FILE_NAME_PATTERN: Regex = Regex("^[a-z][a-z0-9]*(-[a-z0-9]+)*\\.yaml$")

    /**
     * Returns true when [assetPath], relative to the assets root, is an analyzer descriptor:
     * a file directly in [ANALYZER_DIR] whose name matches [FILE_NAME_PATTERN].
     *
     * @since apiLevel 1
     */
    public fun isAnalyzerDescriptor(assetPath: String): Boolean = matchesDir(assetPath, ANALYZER_DIR)

    /**
     * Returns true when [assetPath], relative to the assets root, is an analyzer config file:
     * a file directly in [CONFIG_DIR] whose name matches [FILE_NAME_PATTERN].
     *
     * @since apiLevel 1
     */
    public fun isAnalyzerConfig(assetPath: String): Boolean = matchesDir(assetPath, CONFIG_DIR)

    /**
     * Returns the file name for the descriptor or config file with [id], for example
     * `identity-request.yaml` for `identity_request`.
     *
     * @throws IllegalArgumentException when [id] is not lower snake case or looks like a
     *   requirement number.
     * @since apiLevel 1
     */
    public fun fileNameFor(id: String): String {
        require(FeatureDescriptor.ID_PATTERN.matches(id)) { "\"$id\" is not lower snake case." }
        require(!FeatureDescriptor.REQUIREMENT_NUMBER_PATTERN.containsMatchIn(id)) {
            "\"$id\" looks like a requirement number. Use a descriptive name."
        }
        return id.replace('_', '-') + ".yaml"
    }

    /**
     * Returns the ID that belongs to [fileName], or null when the name does not match
     * [FILE_NAME_PATTERN]. Discovery uses it to check that a file name and the `id` inside agree.
     *
     * @since apiLevel 1
     */
    public fun idForFileName(fileName: String): String? {
        if (!FILE_NAME_PATTERN.matches(fileName)) return null
        return fileName.removeSuffix(".yaml").replace('-', '_')
    }

    private fun matchesDir(assetPath: String, dir: String): Boolean {
        val prefix = "$dir/"
        if (!assetPath.startsWith(prefix)) return false
        return FILE_NAME_PATTERN.matches(assetPath.substring(prefix.length))
    }
}
