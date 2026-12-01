package dev.nightjar.mast.quality.static.replay

import com.charleskorn.kaml.Yaml
import com.charleskorn.kaml.YamlException
import com.charleskorn.kaml.YamlList
import com.charleskorn.kaml.YamlMap
import com.charleskorn.kaml.YamlNull
import com.charleskorn.kaml.YamlScalar
import dev.nightjar.mast.core.api.model.detection.IncidentType

/**
 * The stored precision and recall of one analyzer, in percentage points (0 to 100). A null value
 * means the corpus had no data for it when the baseline was made.
 *
 * @property types the incident types the analyzer is measured on. Recall counts the labelled
 *   fixtures of these types, so an analyzer that stops raising anything still loses recall.
 */
data class BaselineEntry(
    val analyzerId: String,
    val version: Int,
    val types: Set<IncidentType>,
    val precision: Double?,
    val recall: Double?,
)

/**
 * `replay-baseline.json`:
 * `{"format": 1, "analyzers": {"<id>": {"version": 3, "types": ["SIM_ID_REQUESTED"], "precision": 92.5, "recall": 80.0}}}`.
 *
 * The replay report holds a `baseline_candidate` in the same shape, ready to copy here after a
 * reviewed analyzer change.
 */
class ReplayBaseline(val entries: Map<String, BaselineEntry>) {
    companion object {
        const val FORMAT: Int = 1
        val EMPTY: ReplayBaseline = ReplayBaseline(emptyMap())

        fun read(text: String): ReplayBaseline {
            val root = try {
                Yaml.default.parseToYamlNode(text)
            } catch (e: YamlException) {
                throw ReplayInputException("baseline: not readable: ${e.message}")
            }
            if (root !is YamlMap) throw ReplayInputException("baseline: not an object")
            val format = (CorpusManifest.field(root, "format") as? YamlScalar)?.content?.toIntOrNull()
            if (format != FORMAT) throw ReplayInputException("baseline: format is not $FORMAT")
            val analyzers = CorpusManifest.field(root, "analyzers") as? YamlMap
                ?: throw ReplayInputException("baseline: analyzers is not an object")
            val entries = LinkedHashMap<String, BaselineEntry>()
            for ((key, node) in analyzers.entries) {
                val id = key.content
                if (id.isBlank()) throw ReplayInputException("baseline: an analyzer id is empty")
                val map = node as? YamlMap ?: throw ReplayInputException("baseline $id: not an object")
                val version = (CorpusManifest.field(map, "version") as? YamlScalar)?.content?.toIntOrNull()
                    ?.takeIf { it >= 0 } ?: throw ReplayInputException("baseline $id: version is not a whole number")
                val types = (CorpusManifest.field(map, "types") as? YamlList)?.items?.mapTo(LinkedHashSet()) { item ->
                    val name = (item as? YamlScalar)?.content
                    IncidentType.entries.firstOrNull { it.name == name }
                        ?: throw ReplayInputException("baseline $id: $name is not an incident type")
                } ?: throw ReplayInputException("baseline $id: types is not a list")
                entries[id] = BaselineEntry(id, version, types, percent(map, "precision", id), percent(map, "recall", id))
            }
            return ReplayBaseline(entries)
        }

        private fun percent(map: YamlMap, key: String, id: String): Double? =
            when (val node = CorpusManifest.field(map, key)) {
                null, is YamlNull -> null
                is YamlScalar -> node.content.toDoubleOrNull()?.takeIf { it.isFinite() && it in 0.0..100.0 }
                    ?: throw ReplayInputException("baseline $id: $key is not a number from 0 to 100")
                else -> throw ReplayInputException("baseline $id: $key is not a number")
            }
    }
}
