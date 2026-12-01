package dev.nightjar.mast.replay.engine

import android.content.res.AssetManager
import dev.nightjar.mast.core.api.analyzer.Analyzer
import dev.nightjar.mast.correlation.rules.CorrelationRuleLoader
import dev.nightjar.mast.correlation.rules.RuleFile
import dev.nightjar.mast.correlation.types.CardFile
import dev.nightjar.mast.correlation.types.IncidentTypeCardLoader
import dev.nightjar.mast.detection.runtime.compile.AnalyzerAsset
import dev.nightjar.mast.detection.runtime.compile.AnalyzerAssetSource
import dev.nightjar.mast.detection.runtime.compile.AnalyzerListing
import dev.nightjar.mast.detection.runtime.compile.AssetManagerAnalyzerSource
import dev.nightjar.mast.detection.runtime.compile.UnreadableRoot
import dev.nightjar.mast.replay.pipeline.detection.BaselineMetricNames
import java.io.File
import java.io.IOException
import java.io.InputStream

/** One text file that the replay loads: its name and its text. */
data class TextFile(val name: String, val text: String)

/**
 * The data that a replay runs with: the same analyzer descriptors, baseline metric names,
 * incident-type cards and correlation rules that the app loads.
 *
 * @property analyzers the analyzer descriptor files.
 * @property baselineConfig opens the baseline metric file. It may throw an [IOException].
 * @property cards the incident-type card files.
 * @property rules the correlation rule files.
 * @property loadProblems files that could not be read, in plain words.
 * @property kotlinAnalyzers makes the Kotlin analyzers, by descriptor ID. It runs once per replay,
 *   so no analyzer state passes from one replay to the next.
 * @property archivedDescriptor gives the text of an older descriptor version, or null when the
 *   archive does not hold it. A replay pinned to that version compiles it.
 */
class ReplayParts(
    val analyzers: AnalyzerAssetSource,
    val baselineConfig: () -> InputStream,
    val cards: List<TextFile>,
    val rules: List<TextFile>,
    val loadProblems: List<String> = emptyList(),
    val kotlinAnalyzers: () -> Map<String, Analyzer> = { emptyMap() },
    val archivedDescriptor: (id: String, version: Int) -> String? = { _, _ -> null },
) {
    /** The cards as the correlation loader takes them. */
    internal fun cardFiles(): List<CardFile> = cards.map { CardFile(it.name, it.text) }

    /** The rules as the correlation loader takes them. */
    internal fun ruleFiles(): List<RuleFile> = rules.map { RuleFile(it.name, it.text) }

    companion object {
        /** The most bytes read from one card, rule or descriptor file. A longer file fails its loader check. */
        const val MAX_FILE_BYTES: Int = 256 * 1024

        /** The most files read from one folder. */
        const val MAX_FILES: Int = 512

        /** The data in the merged assets of the app, for the on-phone replay. It reads files: call it off the main thread. */
        fun fromAssets(
            assets: AssetManager,
            kotlinAnalyzers: () -> Map<String, Analyzer> = { emptyMap() },
            archivedDescriptor: (String, Int) -> String? = { _, _ -> null },
        ): ReplayParts {
            val problems = ArrayList<String>()
            val cards = readAssets(assets, IncidentTypeCardLoader.ASSET_DIR, problems)
            val rules = readAssets(assets, CorrelationRuleLoader.ASSET_DIR, problems)
            return ReplayParts(
                analyzers = AssetManagerAnalyzerSource(assets),
                baselineConfig = { assets.open(BaselineMetricNames.ASSET_PATH) },
                cards = cards,
                rules = rules,
                loadProblems = problems,
                kotlinAnalyzers = kotlinAnalyzers,
                archivedDescriptor = archivedDescriptor,
            )
        }

        /**
         * The data in asset folders on disk, for the command-line replay and the tests, for example
         * `core/detection/src/main/assets` and `core/correlation/src/main/assets`. Each folder may
         * hold `analyzers/`, `analyzer-config/baselines.yaml`, `incident-types/` and
         * `correlation-rules/`. The first folder with the baseline file gives it.
         */
        fun fromDirectories(
            assetRoots: List<File>,
            kotlinAnalyzers: () -> Map<String, Analyzer> = { emptyMap() },
            archivedDescriptor: (String, Int) -> String? = { _, _ -> null },
        ): ReplayParts {
            require(assetRoots.isNotEmpty()) { "Give at least one asset folder." }
            val problems = ArrayList<String>()
            val cards = assetRoots.flatMap { readFolder(File(it, IncidentTypeCardLoader.ASSET_DIR), problems) }
            val rules = assetRoots.flatMap { readFolder(File(it, CorrelationRuleLoader.ASSET_DIR), problems) }
            val baseline = assetRoots.map { File(it, BaselineMetricNames.ASSET_PATH) }.firstOrNull { it.isFile }
            if (baseline == null) problems += "No ${BaselineMetricNames.ASSET_PATH} in the asset folders."
            return ReplayParts(
                analyzers = DirectoryAnalyzerSource(assetRoots),
                baselineConfig = {
                    baseline?.inputStream() ?: throw IOException("No ${BaselineMetricNames.ASSET_PATH} in the asset folders.")
                },
                cards = cards,
                rules = rules,
                loadProblems = problems,
                kotlinAnalyzers = kotlinAnalyzers,
                archivedDescriptor = archivedDescriptor,
            )
        }

        private fun readAssets(assets: AssetManager, dir: String, problems: MutableList<String>): List<TextFile> {
            val names = try {
                assets.list(dir).orEmpty().filter { it.endsWith(YAML) }.sorted()
            } catch (e: IOException) {
                problems += "The folder $dir cannot be listed."
                return emptyList()
            }
            if (names.size > MAX_FILES) problems += "The folder $dir has more than $MAX_FILES files."
            return names.take(MAX_FILES).mapNotNull { name ->
                try {
                    assets.open("$dir/$name").use { TextFile(name, readBounded(it)) }
                } catch (e: IOException) {
                    problems += "The file $dir/$name cannot be read."
                    null
                }
            }
        }

        private fun readFolder(dir: File, problems: MutableList<String>): List<TextFile> {
            if (!dir.isDirectory) return emptyList()
            val files = dir.listFiles()?.filter { it.isFile && it.name.endsWith(YAML) }?.sortedBy { it.name }
            if (files == null) {
                problems += "The folder $dir cannot be listed."
                return emptyList()
            }
            if (files.size > MAX_FILES) problems += "The folder $dir has more than $MAX_FILES files."
            return files.take(MAX_FILES).mapNotNull { file ->
                try {
                    file.inputStream().use { TextFile(file.name, readBounded(it)) }
                } catch (e: IOException) {
                    problems += "The file $file cannot be read."
                    null
                }
            }
        }

        /** Reads at most one byte more than [MAX_FILE_BYTES], so the loader sees that the file is too long. */
        private fun readBounded(input: InputStream): String = String(input.readNBytes(MAX_FILE_BYTES + 1), Charsets.UTF_8)

        private const val YAML = ".yaml"
    }
}

/** The analyzer descriptor files in the `analyzers/` folder of each asset folder. */
internal class DirectoryAnalyzerSource(private val roots: List<File>) : AnalyzerAssetSource {
    override fun list(): AnalyzerListing {
        val assets = ArrayList<AnalyzerAsset>()
        val unreadable = ArrayList<UnreadableRoot>()
        for (root in roots) {
            val dir = File(root, AnalyzerAssetSource.ANALYZER_DIR)
            if (!dir.isDirectory) continue
            val files = dir.listFiles()
            if (files == null) {
                unreadable += UnreadableRoot(dir.path, "The folder cannot be listed.")
                continue
            }
            for (file in files.filter { it.isFile }.sortedBy { it.name }) {
                assets += AnalyzerAsset(file.path, file.name) { file.inputStream() }
            }
        }
        return AnalyzerListing(assets, unreadable)
    }
}
