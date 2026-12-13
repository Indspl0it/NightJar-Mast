// Device profiles, and the compatibility matrix generated from them.

import groovy.json.JsonOutput
import groovy.json.JsonSlurper
import java.security.MessageDigest

plugins {
    alias(libs.plugins.nightjar.android.library)
}

/**
 * Writes the device x feature compatibility matrix.
 *
 * Inputs: every device profile (`src/main/assets/devices/<name>.json`), every committed probe
 * report (`probe-reports/<profile>.json`) and every feature descriptor
 * (`<module>/src/main/assets/features/<name>.yaml`).
 *
 * Outputs, all deterministic (no time stamps), so the checksum compares content only:
 * - `build/compat/compat-matrix.json` and `build/compat/compat-matrix.md`: one row per device, one
 *   column per feature id. A cell is `Proven`, `Feasible`, `Investigate`, `Needs L2`, `Needs L3` or
 *   `Not available (<reason>)`.
 * - `build/compat/compat-matrix.md.sha256`: the checksum of the Markdown file.
 * - the same JSON as the app asset `compat/compat-matrix.json`.
 *
 * A cell comes from the probe report of the device when the report has the feature. Otherwise it
 * comes from the profile and the descriptor alone and ends with `(declared, not probed)`.
 * The probe report format is the one that the app writes (CompatJson in :dal:registry).
 */
@CacheableTask
abstract class CompatMatrixTask : DefaultTask() {
    @get:InputFiles
    @get:PathSensitive(PathSensitivity.RELATIVE)
    abstract val profiles: ConfigurableFileCollection

    @get:InputFiles
    @get:PathSensitive(PathSensitivity.RELATIVE)
    abstract val probeReports: ConfigurableFileCollection

    @get:InputFiles
    @get:PathSensitive(PathSensitivity.RELATIVE)
    abstract val features: ConfigurableFileCollection

    @get:OutputDirectory
    abstract val outputDir: DirectoryProperty

    @get:OutputDirectory
    abstract val assetsDir: DirectoryProperty

    private class Feature(
        val id: String,
        val status: String,
        val minLevel: String,
        val tiers: List<String>,
        val requiresAll: List<String>,
    )

    private class Device(val id: String, val oemExtension: String?, val otaLogs: String, val writableNv: Boolean)

    private class Cell(val value: String, val reason: String?, val declared: Boolean) {
        fun text(): String = buildString {
            append(value)
            if (reason != null) append(" (").append(reason).append(')')
            if (declared) append(" (declared, not probed)")
        }
    }

    @TaskAction
    fun generate() {
        val featureList = features.files.sortedBy { it.name }.map { parseFeature(it) }
        val duplicates = featureList.groupBy { it.id }.filterValues { it.size > 1 }.keys
        if (duplicates.isNotEmpty()) throw GradleException("Two feature descriptors use the id: ${duplicates.sorted()}")
        val sortedFeatures = featureList.sortedBy { it.id }

        val devices = profiles.files.filter { it.name.endsWith(".json") }.map { parseDevice(it) }.sortedBy { it.id }
        val deviceIds = devices.map { it.id }.toSet()
        val reports = probeReports.files.filter { it.name.endsWith(".json") }.associate { file ->
            val (profile, cells) = parseReport(file)
            if (profile !in deviceIds) throw GradleException("${file.name}: no device profile has the id $profile.")
            if (file.name !=
                "$profile.json"
            ) {
                throw GradleException("${file.name}: the file name must be $profile.json.")
            }
            profile to cells
        }

        val rows = devices.map { device ->
            val report = reports[device.id]
            device to sortedFeatures.associate { feature ->
                feature.id to (report?.get(feature.id) ?: declaredCell(device, feature))
            }
        }

        val json = renderJson(sortedFeatures.map { it.id }, rows, reports.keys)
        val md = renderMarkdown(sortedFeatures.map { it.id }, rows)
        val out = outputDir.get().asFile.apply { mkdirs() }
        File(out, "compat-matrix.json").writeText(json)
        File(out, "compat-matrix.md").writeText(md)
        File(out, "compat-matrix.md.sha256").writeText("${sha256(md.toByteArray())}  compat-matrix.md\n")
        val assets = File(assetsDir.get().asFile, "compat").apply { mkdirs() }
        File(assets, "compat-matrix.json").writeText(json)
    }

    private fun declaredCell(device: Device, feature: Feature): Cell {
        val reason = when {
            feature.requiresAll.any { it.startsWith("oem.") } && device.oemExtension.isNullOrBlank() -> "oem_absent"

            feature.requiresAll.any { it.startsWith("ctl.nv.") } &&
                (device.id.startsWith("generic-") || !device.writableNv) -> "no_verified_nv_paths"

            (feature.status == "t2_only" || feature.tiers == listOf("T2")) && device.otaLogs == "encrypted" -> "t2_only"

            else -> null
        }
        if (reason != null) return Cell("Not available", reason, declared = true)
        return when (feature.minLevel) {
            "L2" -> Cell("Needs L2", null, declared = true)
            "L3" -> Cell("Needs L3", null, declared = true)
            else -> Cell(statusLabel(feature.status), null, declared = true)
        }
    }

    private fun statusLabel(status: String): String = when (status) {
        "proven" -> "Proven"
        "feasible", "t2_only" -> "Feasible"
        else -> "Investigate"
    }

    /** Reads the top-level keys of a descriptor that the matrix needs. Flow and block lists both work. */
    private fun parseFeature(file: File): Feature {
        val lines = file.readLines()
        fun scalar(key: String): String? = lines.firstOrNull { it.startsWith("$key:") }
            ?.substringAfter(':')?.substringBefore(" #")?.trim()?.trim('"', '\'')?.takeIf { it.isNotEmpty() }
        fun list(lines: List<String>, key: String, indent: String): List<String> {
            val at = lines.indexOfFirst { it.startsWith("$indent$key:") }
            if (at < 0) return emptyList()
            val rest = lines[at].substringAfter(':').substringBefore(" #").trim()
            if (rest.startsWith("[")) {
                return rest.removePrefix("[").substringBefore(']').split(',').map {
                    it.trim().trim('"', '\'')
                }.filter { it.isNotEmpty() }
            }
            return lines.drop(at + 1)
                .takeWhile { it.startsWith("$indent  ") || it.isBlank() }
                .map { it.trim() }
                .filter { it.startsWith("- ") }
                .map { it.removePrefix("- ").trim().trim('"', '\'') }
        }
        val id = scalar("id") ?: throw GradleException("${file.name}: the descriptor has no id.")
        if (!Regex(
                "[a-z][a-z0-9]*(_[a-z0-9]+)*",
            ).matches(id)
        ) {
            throw GradleException("${file.name}: bad feature id $id.")
        }
        val requiresAt = lines.indexOfFirst { it.startsWith("requires:") }
        val requiresBlock = if (requiresAt < 0) {
            emptyList()
        } else {
            lines.drop(requiresAt + 1).takeWhile { it.startsWith(" ") || it.isBlank() }
        }
        return Feature(
            id = id,
            status = scalar("status") ?: "investigate",
            minLevel = scalar("min_install_level") ?: "L1",
            tiers = list(lines, "tiers", ""),
            requiresAll = list(requiresBlock, "all", "  "),
        )
    }

    private fun parseDevice(file: File): Device {
        val root = JsonSlurper().parse(file) as? Map<*, *> ?: throw GradleException("${file.name}: not a JSON object.")
        val id = root["profile"] as? String ?: throw GradleException("${file.name}: no profile id.")
        val nv = root["nv_allowlist"] as? List<*> ?: emptyList<Any>()
        val writable = nv.any { entry -> (entry as? Map<*, *>)?.get("writable") != false }
        // One network type in plain text is enough for the capabilities that need plain logs, so the
        // state of the phone is encrypted only when every type is encrypted.
        val profileValue = root["ota_logs"] as? String ?: "unknown"
        val perType = root["ota_rats"] as? Map<*, *> ?: emptyMap<Any, Any>()
        val states = listOf("lte", "gsm", "umts", "nr").map { perType[it] as? String ?: profileValue }
        val otaLogs = when {
            states.all { it == "encrypted" } -> "encrypted"
            states.any { it == "plaintext" } -> "plaintext"
            else -> "unknown"
        }
        return Device(
            id = id,
            oemExtension = root["oem_extension"] as? String,
            otaLogs = otaLogs,
            writableNv = writable,
        )
    }

    private fun parseReport(file: File): Pair<String, Map<String, Cell>> {
        val root = JsonSlurper().parse(file) as? Map<*, *> ?: throw GradleException("${file.name}: not a JSON object.")
        if ((root["schemaVersion"] as? Number)?.toInt() !=
            1
        ) {
            throw GradleException("${file.name}: unknown schemaVersion.")
        }
        val profile = root["profile"] as? String ?: throw GradleException("${file.name}: no profile id.")
        val features = root["features"] as? Map<*, *> ?: throw GradleException("${file.name}: no features object.")
        val labels = setOf("Proven", "Feasible", "Investigate", "Needs L2", "Needs L3", "Not available")
        val cells = features.entries.associate { (key, raw) ->
            val cell = raw as? Map<*, *> ?: throw GradleException("${file.name}: $key is not an object.")
            val value = cell["value"] as? String
            if (value !in labels) throw GradleException("${file.name}: $key has an unknown value $value.")
            val reason = cell["reason"] as? String
            if ((value == "Not available") != (reason != null)) {
                throw GradleException("${file.name}: $key must have a reason exactly when it is not available.")
            }
            key.toString() to Cell(value!!, reason, declared = false)
        }
        return profile to cells
    }

    private fun renderJson(
        features: List<String>,
        rows: List<Pair<Device, Map<String, Cell>>>,
        probed: Set<String>,
    ): String {
        val q = { s: String -> JsonOutput.toJson(s) }
        val sb = StringBuilder()
        sb.append("{\n  \"schemaVersion\": 1,\n  \"features\": [")
        sb.append(features.joinToString(", ") { q(it) })
        sb.append("],\n  \"devices\": [")
        rows.forEachIndexed { i, (device, cells) ->
            sb.append(if (i == 0) "\n" else ",\n")
            sb.append("    {\"profile\": ").append(q(device.id))
            sb.append(", \"probed\": ").append(device.id in probed)
            sb.append(", \"cells\": {")
            sb.append(
                features.joinToString(", ") { f ->
                    val c = cells.getValue(f)
                    val reason = if (c.reason != null) ", \"reason\": ${q(c.reason)}" else ""
                    "${q(f)}: {\"value\": ${q(c.value)}$reason, \"declared\": ${c.declared}}"
                },
            )
            sb.append("}}")
        }
        sb.append(if (rows.isEmpty()) "]\n}\n" else "\n  ]\n}\n")
        return sb.toString()
    }

    private fun renderMarkdown(features: List<String>, rows: List<Pair<Device, Map<String, Cell>>>): String {
        val esc = { s: String -> s.replace("|", "\\|") }
        val sb = StringBuilder()
        sb.append("# Compatibility matrix\n\n")
        sb.append("Generated from the device profiles and the committed probe reports. ")
        sb.append("A cell that ends with \"(declared, not probed)\" comes from the profile only.\n\n")
        sb.append("| Device |")
        features.forEach { sb.append(' ').append(esc(it)).append(" |") }
        sb.append("\n|---|")
        features.forEach { _ -> sb.append("---|") }
        sb.append('\n')
        rows.forEach { (device, cells) ->
            sb.append("| ").append(esc(device.id)).append(" |")
            features.forEach { f -> sb.append(' ').append(esc(cells.getValue(f).text())).append(" |") }
            sb.append('\n')
        }
        return sb.toString()
    }

    private fun sha256(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
}

/**
 * Fails when the copy of the matrix in docs is not the same as the generated one. The checksum
 * comes from the matrix task. Before the docs copy exists, the check has nothing to compare and
 * passes with a note.
 */
abstract class CompatMatrixDocsCheck : DefaultTask() {
    @get:InputFile
    @get:PathSensitive(PathSensitivity.NONE)
    abstract val generatedChecksum: RegularFileProperty

    @get:Optional
    @get:InputFile
    @get:PathSensitive(PathSensitivity.NONE)
    abstract val docsFile: RegularFileProperty

    @TaskAction
    fun compare() {
        if (!docsFile.isPresent) {
            logger.lifecycle("The docs copy of the compatibility matrix is not there yet. Nothing to compare.")
            return
        }
        val expected = generatedChecksum.get().asFile.readText().substringBefore(' ').trim()
        val docs = docsFile.get().asFile
        val text = docs.readText().replace("\r\n", "\n")
        val actual = MessageDigest.getInstance("SHA-256").digest(text.toByteArray())
            .joinToString("") { "%02x".format(it) }
        if (actual != expected) {
            throw GradleException(
                "${docs.name} is older than the generated compatibility matrix. " +
                    "Copy profiles/build/compat/compat-matrix.md to ${docs.path}.",
            )
        }
    }
}

val compatMatrix = tasks.register<CompatMatrixTask>("compatMatrix") {
    group = "documentation"
    description = "Writes the device and feature compatibility matrix to build/compat."
    profiles.from(fileTree("src/main/assets/devices") { include("*.json") })
    probeReports.from(fileTree("probe-reports") { include("*.json") })
    features.from(
        rootProject.subprojects.map { p ->
            fileTree(p.projectDir.resolve("src/main/assets/features")) { include("*.yaml") }
        },
    )
    outputDir.set(layout.buildDirectory.dir("compat"))
    assetsDir.set(layout.buildDirectory.dir("compat-assets"))
}

val compatMatrixDocsCheck = tasks.register<CompatMatrixDocsCheck>("compatMatrixDocsCheck") {
    group = "verification"
    description = "Fails when the docs copy of the compatibility matrix is older than the generated one."
    generatedChecksum.set(compatMatrix.flatMap { it.outputDir.file("compat-matrix.md.sha256") })
    val docsPath = providers.gradleProperty("nightjar.compatMatrix.docsFile").orElse("docs/compat-matrix.md").get()
    val docs = rootProject.file(docsPath)
    if (docs.isFile) docsFile.set(docs)
}

tasks.named("check") { dependsOn(compatMatrixDocsCheck) }

androidComponents {
    onVariants { variant ->
        variant.sources.assets?.addGeneratedSourceDirectory(compatMatrix, CompatMatrixTask::assetsDir)
    }
}
