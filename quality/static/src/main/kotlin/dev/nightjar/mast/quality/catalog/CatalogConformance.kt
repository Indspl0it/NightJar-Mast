package dev.nightjar.mast.quality.catalog

import com.charleskorn.kaml.Yaml
import com.charleskorn.kaml.YamlException
import com.charleskorn.kaml.YamlList
import com.charleskorn.kaml.YamlMap
import com.charleskorn.kaml.YamlNode
import com.charleskorn.kaml.YamlNull
import com.charleskorn.kaml.YamlScalar
import dev.nightjar.mast.dal.api.capability.CapabilityAliases
import dev.nightjar.mast.dal.api.capability.CapabilityCatalog
import dev.nightjar.mast.dal.api.capability.CapabilityId

/** What is wrong with one capability label. */
enum class CatalogProblem(val text: String) {
    /** The label matches the ID pattern, but the catalog has no such entry and no alias. */
    UNKNOWN("is not in the capability catalog"),

    /** A descriptor uses an alias. Nothing resolves aliases at run time, so the analyzer never runs. */
    ALIAS("is an alias. Descriptors must use the catalog ID"),

    /** The label was withdrawn from use. */
    WITHDRAWN("is withdrawn"),

    /** The label is neither a catalog ID pattern nor a recorded alias. */
    NOT_AN_ID("is not a capability ID"),

    /** The same ID appears twice in one list. */
    DUPLICATE("appears twice in the same list"),

    /** An ID is both in requires.all and in optional. */
    REQUIRED_AND_OPTIONAL("is both required and optional"),

    /** The descriptor cannot be read, or a capability field has the wrong shape. */
    UNREADABLE("cannot be checked"),
}

/**
 * One finding. [line] is 1-based, or 0 when the line is unknown. [hint] names the fix when one is
 * known (the catalog ID of an alias, the reason of a withdrawn label).
 */
data class CatalogViolation(
    val file: String,
    val line: Int,
    val label: String,
    val problem: CatalogProblem,
    val hint: String? = null,
) {
    override fun toString(): String {
        val where = if (line > 0) "$file:$line" else file
        val fix = hint?.let { " ($it)" }.orEmpty()
        return "$where: \"$label\" ${problem.text}$fix"
    }
}

/**
 * Checks capability labels against the catalog.
 *
 * - Analyzer descriptors ([checkDescriptor]): every ID in `requires.all`, `requires.any` and
 *   `optional` must be a catalog ID. An alias is an error, because nothing resolves aliases at
 *   run time and the analyzer would never run.
 * - Design label lists ([checkLabels]): a label may be a catalog ID or a recorded alias. A
 *   withdrawn or unknown label is an error.
 *
 * A descriptor that cannot be read is an error too: an unchecked file never passes.
 */
class CatalogConformance(
    private val catalogIds: Set<String>,
    private val aliases: Map<String, String>,
    private val withdrawn: Map<String, String>,
) {
    /** The findings for one descriptor. [file] is the name used in the messages. */
    fun checkDescriptor(file: String, text: String): List<CatalogViolation> {
        if (text.length > MAX_DESCRIPTOR_CHARS) {
            val hint = "larger than $MAX_DESCRIPTOR_CHARS characters"
            return listOf(CatalogViolation(file, 0, file, CatalogProblem.UNREADABLE, hint))
        }
        val root = try {
            Yaml.default.parseToYamlNode(text)
        } catch (e: YamlException) {
            return listOf(CatalogViolation(file, e.line, file, CatalogProblem.UNREADABLE, "YAML error"))
        }
        if (root !is YamlMap) {
            return listOf(CatalogViolation(file, 1, file, CatalogProblem.UNREADABLE, "a descriptor is a YAML map"))
        }
        val out = mutableListOf<CatalogViolation>()
        val required = mutableSetOf<String>()
        when (val requires = field(root, "requires")) {
            null, is YamlNull -> Unit
            is YamlMap -> {
                for ((key, value) in requires.entries) {
                    if (key.content != "all" && key.content != "any") continue
                    val ids = idList(file, "requires.${key.content}", value, out)
                    if (key.content == "all") required += ids.map { it.second }
                    ids.forEach { (line, id) -> checkId(file, line, id, aliasAllowed = false)?.let { out += it } }
                }
            }
            else -> out += unreadable(file, requires, "requires", "must be a map")
        }
        field(root, "optional")?.let { optional ->
            if (optional !is YamlNull) {
                idList(file, "optional", optional, out).forEach { (line, id) ->
                    checkId(file, line, id, aliasAllowed = false)?.let { out += it }
                    if (id in required) out += CatalogViolation(file, line, id, CatalogProblem.REQUIRED_AND_OPTIONAL)
                }
            }
        }
        return out
    }

    /**
     * The findings for a list of design labels, one per line. Blank lines and lines that start with
     * `#` are skipped. Aliases are allowed here.
     */
    fun checkLabels(file: String, text: String): List<CatalogViolation> =
        text.lineSequence()
            .take(MAX_LABEL_LINES)
            .mapIndexedNotNull { index, raw ->
                val label = raw.trim()
                if (label.isEmpty() || label.startsWith("#")) {
                    null
                } else {
                    checkId(file, index + 1, label, aliasAllowed = true)
                }
            }
            .toList()

    private fun checkId(file: String, line: Int, label: String, aliasAllowed: Boolean): CatalogViolation? {
        withdrawn[label]?.let { reason -> return CatalogViolation(file, line, label, CatalogProblem.WITHDRAWN, reason) }
        if (label in catalogIds) return null
        aliases[label]?.let { target ->
            return if (aliasAllowed) null else CatalogViolation(file, line, label, CatalogProblem.ALIAS, "use $target")
        }
        val problem = if (CapabilityId.PATTERN.matches(label)) CatalogProblem.UNKNOWN else CatalogProblem.NOT_AN_ID
        return CatalogViolation(file, line, label, problem)
    }

    /** The (line, ID) pairs of one list field. Wrong shapes and duplicates go to [out]. */
    private fun idList(
        file: String,
        name: String,
        node: YamlNode,
        out: MutableList<CatalogViolation>,
    ): List<Pair<Int, String>> {
        if (node is YamlNull) return emptyList()
        if (node !is YamlList) {
            out += unreadable(file, node, name, "must be a list")
            return emptyList()
        }
        val seen = mutableSetOf<String>()
        val ids = mutableListOf<Pair<Int, String>>()
        for (item in node.items.take(MAX_LIST_ITEMS)) {
            if (item !is YamlScalar) {
                out += unreadable(file, item, name, "items must be single values")
                continue
            }
            val id = item.content
            if (!seen.add(id)) {
                out += CatalogViolation(file, lineOf(item), id, CatalogProblem.DUPLICATE, name)
                continue
            }
            ids += lineOf(item) to id
        }
        if (node.items.size > MAX_LIST_ITEMS) {
            out += unreadable(file, node, name, "more than $MAX_LIST_ITEMS items")
        }
        return ids
    }

    private fun field(root: YamlMap, key: String): YamlNode? =
        root.entries.entries.firstOrNull { it.key.content == key }?.value

    private fun lineOf(node: YamlNode): Int = node.path.endLocation.line

    private fun unreadable(file: String, node: YamlNode, name: String, hint: String): CatalogViolation =
        CatalogViolation(file, lineOf(node), name, CatalogProblem.UNREADABLE, hint)

    companion object {
        const val MAX_DESCRIPTOR_CHARS: Int = 1024 * 1024
        const val MAX_LIST_ITEMS: Int = 256
        const val MAX_LABEL_LINES: Int = 100_000

        /** The checker for the catalog and the alias files on the classpath. */
        fun fromCatalog(): CatalogConformance {
            val aliases = CapabilityAliases.load()
            return CatalogConformance(
                catalogIds = CapabilityCatalog.ids.mapTo(mutableSetOf()) { it.value },
                aliases = aliases.aliases.mapValues { it.value.value },
                withdrawn = aliases.withdrawn,
            )
        }
    }
}
