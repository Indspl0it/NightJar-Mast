package dev.nightjar.mast.dal.api.capability

/**
 * Older capability labels and where they point.
 *
 * Older labels used several names for one capability. An alias maps one such label to its catalog
 * ID. A withdrawn label is one that no feature may use any more. Both lists come from the resource
 * files [ALIASES_RESOURCE] and [WITHDRAWN_RESOURCE]. [parse] rejects every file that breaks a rule
 * stated in the file header, so a bad file stops the build instead of hiding a wrong ID.
 *
 * @property aliases Each alias, mapped to its catalog ID.
 * @property withdrawn Each withdrawn label, mapped to the reason it was withdrawn.
 * @since apiLevel 1
 */
public class CapabilityAliases private constructor(
    public val aliases: Map<String, CapabilityId>,
    public val withdrawn: Map<String, String>,
    private val catalogIds: Set<CapabilityId>,
) {
    /**
     * Returns the catalog ID that [label] names. A catalog ID returns itself and an alias returns
     * its target. A withdrawn or unknown label returns null. Matching is exact and case-sensitive.
     *
     * @since apiLevel 1
     */
    public fun resolve(label: String): CapabilityId? {
        val direct = CapabilityId.parseOrNull(label)
        if (direct != null && direct in catalogIds) return direct
        return aliases[label]
    }

    /**
     * True when [label] is a withdrawn label.
     *
     * @since apiLevel 1
     */
    public fun isWithdrawn(label: String): Boolean = label in withdrawn

    /** @since apiLevel 1 */
    public companion object {
        /**
         * The classpath path of the alias file.
         *
         * @since apiLevel 1
         */
        public const val ALIASES_RESOURCE: String = "/capabilities/aliases.properties"

        /**
         * The classpath path of the withdrawn-label file.
         *
         * @since apiLevel 1
         */
        public const val WITHDRAWN_RESOURCE: String = "/capabilities/withdrawn.properties"

        private val LABEL = Regex("^[a-z0-9_]+(\\.[a-z0-9_]+)*$")

        /**
         * Reads both resource files from the classpath and checks them against [CapabilityCatalog].
         *
         * @throws IllegalStateException when a resource file is missing.
         * @throws IllegalArgumentException when a file breaks a rule.
         * @since apiLevel 1
         */
        public fun load(): CapabilityAliases =
            parse(readResource(ALIASES_RESOURCE), readResource(WITHDRAWN_RESOURCE), CapabilityCatalog.ids)

        /**
         * Parses the alias file text [aliasesText] and the withdrawn file text [withdrawnText] and
         * checks every header rule against [catalogIds].
         *
         * @throws IllegalArgumentException with the file name and line number of the first broken rule.
         * @since apiLevel 1
         */
        public fun parse(
            aliasesText: String,
            withdrawnText: String,
            catalogIds: Set<CapabilityId> = CapabilityCatalog.ids,
        ): CapabilityAliases {
            val aliasLines = readLines(ALIASES_RESOURCE, aliasesText)
            val withdrawnLines = readLines(WITHDRAWN_RESOURCE, withdrawnText)
            val aliasKeys = aliasLines.map { it.key }.toSet()

            val aliases = LinkedHashMap<String, CapabilityId>()
            for (line in aliasLines) {
                line.require(!isCatalogId(line.key, catalogIds)) {
                    "alias \"${line.key}\" is a catalog ID. An alias must not shadow a catalog entry"
                }
                line.requireLabel(line.value, "target")
                line.require(line.value !in aliasKeys) {
                    "alias \"${line.key}\" points to the alias \"${line.value}\". Point to the catalog ID"
                }
                val target = CapabilityId.parseOrNull(line.value)
                line.require(target != null && target in catalogIds) {
                    "alias \"${line.key}\" points to \"${line.value}\", which is not in the capability catalog"
                }
                aliases[line.key] = checkNotNull(target)
            }

            val withdrawn = LinkedHashMap<String, String>()
            for (line in withdrawnLines) {
                line.require(!isCatalogId(line.key, catalogIds)) {
                    "withdrawn label \"${line.key}\" is a catalog ID"
                }
                line.require(line.key !in aliasKeys) {
                    "withdrawn label \"${line.key}\" is also an alias"
                }
                line.require(line.value.isNotEmpty()) {
                    "withdrawn label \"${line.key}\" has no reason"
                }
                withdrawn[line.key] = line.value
            }
            return CapabilityAliases(aliases.toMap(), withdrawn.toMap(), catalogIds.toSet())
        }

        private fun isCatalogId(label: String, catalogIds: Set<CapabilityId>): Boolean {
            val id = CapabilityId.parseOrNull(label) ?: return false
            return id in catalogIds
        }

        private fun readResource(path: String): String {
            val stream = checkNotNull(CapabilityAliases::class.java.getResourceAsStream(path)) {
                "Missing capability resource $path"
            }
            return stream.reader(Charsets.UTF_8).use { it.readText() }
        }

        /** Splits [text] into checked key-value lines. Checks syntax, case, duplicates and order. */
        private fun readLines(file: String, text: String): List<Line> {
            val result = mutableListOf<Line>()
            var previous: String? = null
            text.removePrefix("\uFEFF").lines().forEachIndexed { index, raw ->
                val trimmed = raw.trim()
                if (trimmed.isEmpty() || trimmed.startsWith("#")) return@forEachIndexed
                val number = index + 1
                val separator = trimmed.indexOf('=')
                require(separator >= 0) { "$file line $number: expected <label> = <value>" }
                val line = Line(
                    file = file,
                    number = number,
                    key = trimmed.substring(0, separator).trim(),
                    value = trimmed.substring(separator + 1).trim(),
                )
                line.requireLabel(line.key, "label")
                line.require(result.none { it.key == line.key }) { "duplicate label \"${line.key}\"" }
                val before = previous
                line.require(before == null || before < line.key) {
                    "label \"${line.key}\" is out of alphabetical order. It must come before \"$before\""
                }
                previous = line.key
                result += line
            }
            return result
        }

        private fun Line.requireLabel(text: String, what: String) {
            require(text.isNotEmpty()) { "empty $what" }
            require(text == text.lowercase()) { "$what \"$text\" is not lower case" }
            require(LABEL.matches(text)) {
                "$what \"$text\" may contain only lower-case letters, digits, underscores and single dots"
            }
        }
    }

    private class Line(val file: String, val number: Int, val key: String, val value: String) {
        inline fun require(condition: Boolean, message: () -> String) {
            kotlin.require(condition) { "$file line $number: ${message()}" }
        }
    }
}
