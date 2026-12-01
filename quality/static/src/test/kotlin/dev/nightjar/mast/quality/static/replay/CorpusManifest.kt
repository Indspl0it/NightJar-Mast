package dev.nightjar.mast.quality.static.replay

import com.charleskorn.kaml.Yaml
import com.charleskorn.kaml.YamlException
import com.charleskorn.kaml.YamlList
import com.charleskorn.kaml.YamlMap
import com.charleskorn.kaml.YamlNode
import com.charleskorn.kaml.YamlNull
import com.charleskorn.kaml.YamlScalar
import dev.nightjar.mast.core.api.model.detection.IncidentType
import java.io.File

/** A manifest or baseline that cannot be used. The gate fails on it: unknown never reads as passed. */
class ReplayInputException(message: String) : Exception(message)

/**
 * Reads `quality/corpus/manifest.yaml` and finds each fixture file.
 *
 * Committed entries resolve `path` below the corpus folder. Downloaded entries (GPL sources) resolve
 * to `<downloadDir>/<id>`: the replay job downloads them there before the gate runs. The gate itself
 * never downloads anything.
 */
object CorpusManifest {
    const val MAX_ENTRIES: Int = 1_000
    private val ID = Regex("[a-z0-9][a-z0-9-]{2,79}")
    private val SHA256 = Regex("[0-9a-f]{64}")
    private val PATH = Regex("[a-z0-9][a-z0-9._/-]*")
    private const val BENIGN = "benign"

    fun read(text: String, corpusDir: File, downloadDir: File): List<ReplayFixture> {
        val root = try {
            Yaml.default.parseToYamlNode(text)
        } catch (e: YamlException) {
            throw ReplayInputException("manifest: not readable: ${e.message}")
        }
        if (root !is YamlMap) throw ReplayInputException("manifest: not a map")
        val items = when (val node = field(root, "entries")) {
            is YamlList -> node.items
            null, is YamlNull -> throw ReplayInputException("manifest: no entries list")
            else -> throw ReplayInputException("manifest: entries is not a list")
        }
        if (items.size > MAX_ENTRIES) throw ReplayInputException("manifest: more than $MAX_ENTRIES entries")
        val seen = HashSet<String>()
        return items.mapIndexed { i, node ->
            val entry = entry(node, "entries[$i]", corpusDir, downloadDir)
            if (!seen.add(entry.id)) throw ReplayInputException("manifest: id ${entry.id} is listed twice")
            entry
        }
    }

    private fun entry(node: YamlNode, where: String, corpusDir: File, downloadDir: File): ReplayFixture {
        val map = node as? YamlMap ?: throw ReplayInputException("$where: not a map")
        val allowed = setOf("id", "sha256", "source", "license", "labels", "days", "redacted", "path", "url", "fast")
        map.entries.keys.map { it.content }.firstOrNull { it !in allowed }
            ?.let { throw ReplayInputException("$where: unknown key $it") }
        val id = text(map, "id", where)
        if (!ID.matches(id)) throw ReplayInputException("$where: id $id is not lower-case words with dashes")
        val at = "$where ($id)"
        val sha = text(map, "sha256", at)
        if (!SHA256.matches(sha)) throw ReplayInputException("$at: sha256 is not 64 lower-case hex digits")
        val sourceKey = text(map, "source", at)
        val source = CorpusSource.of(sourceKey) ?: throw ReplayInputException("$at: unknown source $sourceKey")
        if (text(map, "license", at).isBlank()) throw ReplayInputException("$at: license is empty")
        if (optionalText(map, "redacted", at) != "true") throw ReplayInputException("$at: redacted must be true")

        val labels = (field(map, "labels") as? YamlList)?.items?.map {
            (it as? YamlScalar)?.content ?: throw ReplayInputException("$at: a label is not text")
        } ?: throw ReplayInputException("$at: labels is missing or not a list")
        if (labels.isEmpty()) throw ReplayInputException("$at: labels is empty")
        if (labels.toSet().size != labels.size) throw ReplayInputException("$at: a label is listed twice")
        val benign = BENIGN in labels
        if (benign && labels.size != 1) throw ReplayInputException("$at: benign cannot be mixed with incident labels")
        val expected = if (benign) {
            emptySet()
        } else {
            labels.mapTo(LinkedHashSet()) { label ->
                IncidentType.entries.firstOrNull { it.name == label }
                    ?: throw ReplayInputException("$at: label $label is not an incident type")
            }
        }
        val days = optionalText(map, "days", at)?.let {
            it.toDoubleOrNull()?.takeIf { d -> d.isFinite() && d > 0 } ?: throw ReplayInputException("$at: days $it is not a positive number")
        }
        if (benign && days == null) throw ReplayInputException("$at: a benign entry needs days")
        val fast = when (val f = optionalText(map, "fast", at)) {
            null, "false" -> false
            "true" -> true
            else -> throw ReplayInputException("$at: fast $f is not true or false")
        }

        val path = optionalText(map, "path", at)
        val url = optionalText(map, "url", at)
        val file = if (source.committed) {
            if (url != null) throw ReplayInputException("$at: a committed source has no url")
            val relative = path ?: throw ReplayInputException("$at: a committed source needs a path")
            if (!PATH.matches(relative) || relative.split('/').any { it == ".." || it == "." }) {
                throw ReplayInputException("$at: path $relative is not a plain path below the corpus folder")
            }
            File(corpusDir, relative)
        } else {
            if (path != null) throw ReplayInputException("$at: a ${source.key} entry is never committed, so it has no path")
            if (url == null || !url.startsWith("https://")) throw ReplayInputException("$at: a ${source.key} entry needs an https url")
            File(downloadDir, id)
        }
        return ReplayFixture(id, file, sha, source, expected, benign, days, fast)
    }

    private fun text(map: YamlMap, key: String, where: String): String =
        optionalText(map, key, where) ?: throw ReplayInputException("$where: $key is missing")

    private fun optionalText(map: YamlMap, key: String, where: String): String? = when (val node = field(map, key)) {
        null, is YamlNull -> null
        is YamlScalar -> node.content
        else -> throw ReplayInputException("$where: $key is not a single value")
    }

    internal fun field(map: YamlMap, key: String): YamlNode? =
        map.entries.entries.firstOrNull { it.key.content == key }?.value
}
