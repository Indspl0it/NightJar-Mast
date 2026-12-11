package dev.nightjar.mast.replay.cli

import dev.nightjar.mast.core.api.fixtures.FixtureReader
import dev.nightjar.mast.replay.cli.devexport.DevExportEventSource
import dev.nightjar.mast.replay.cli.devexport.DevExportReader
import dev.nightjar.mast.replay.engine.AnalyzerPin
import dev.nightjar.mast.replay.engine.BundleEventSource
import dev.nightjar.mast.replay.engine.DelimitedEventSource
import dev.nightjar.mast.replay.engine.EventLineDecoder
import dev.nightjar.mast.replay.engine.NdjsonEventSource
import dev.nightjar.mast.replay.engine.ReplayEngine
import dev.nightjar.mast.replay.engine.ReplayException
import dev.nightjar.mast.replay.engine.ReplayParts
import dev.nightjar.mast.replay.engine.ReplaySelection
import dev.nightjar.mast.replay.engine.ReplaySource
import dev.nightjar.mast.replay.report.ExpectedFile
import dev.nightjar.mast.replay.report.ExpectedFileException
import dev.nightjar.mast.replay.report.ExpectedScoring
import dev.nightjar.mast.replay.report.ReplayReport
import dev.nightjar.mast.replay.report.ReportDiff
import dev.nightjar.mast.replay.report.ReportFormatException
import dev.nightjar.mast.replay.report.ReportIncident
import dev.nightjar.mast.replay.report.ReportJson
import dev.nightjar.mast.replay.report.ReportKeys
import dev.nightjar.mast.replay.report.ReportScore
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.intOrNull
import java.io.File
import java.io.IOException
import java.io.PrintStream
import java.io.UncheckedIOException
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import kotlin.system.exitProcess

/** Runs the replay command line. See [ReplayCli.USAGE]. */
fun main(args: Array<String>) {
    val code = ReplayCli(File(".").absoluteFile, System.out, System.err).run(args.asList())
    exitProcess(code)
}

/**
 * The replay command line. It runs on the JVM unit-test classpath of the `:replay` module, so the
 * Android-library pipeline modules load without a device.
 *
 * - `run` replays one input and writes `report.json`. With `--expected` it scores the report and
 *   fails when the report does not match the expected file.
 * - `diff` compares two reports.
 * - `suite` replays every input of one folder and scores each one. CI calls it.
 *
 * Exit codes: [EXIT_OK] for success, [EXIT_FAILED] for a failed check (a score that does not pass,
 * or two reports that differ), [EXIT_USAGE] for a bad command line or an input that cannot be read.
 *
 * @param cwd the folder that relative paths start from.
 */
class ReplayCli(private val cwd: File, private val out: PrintStream, private val err: PrintStream) {

    /** Runs the command in [args] and returns the exit code. Never throws for bad input. */
    fun run(args: List<String>): Int = try {
        when (args.firstOrNull()) {
            null -> usageError("Give a command: run, diff or suite.")
            "help", "--help", "-h" -> EXIT_OK.also { out.println(USAGE) }
            "run" -> runCommand(CliArgs.parse(args, RUN_OPTIONS, RUN_FLAGS))
            "diff" -> diffCommand(CliArgs.parse(args, DIFF_OPTIONS, emptySet()))
            "suite" -> suiteCommand(CliArgs.parse(args, SUITE_OPTIONS, RUN_FLAGS))
            else -> usageError("Unknown command: ${args.first()}")
        }
    } catch (e: UsageException) {
        usageError(e.message.orEmpty())
    } catch (e: InputException) {
        inputError(e.message.orEmpty())
    }

    // ---------------------------------------------------------------------------------------------
    // run

    private fun runCommand(args: CliArgs): Int {
        val config = runConfig(args)
        val input = existingFile(args.required("in"), "--in")
        val output = resolve(args.required("out"))
        if (output.canonicalFile == input.canonicalFile) throw UsageException("--out must not be the input file.")
        val expected = args.value("expected")?.let { readExpected(existingFile(it, "--expected")) }

        val report = replay(config, input)
        val scored = expected?.let { ExpectedScoring.scored(report, it) } ?: report
        writeAtomic(output, ReportJson.encode(scored))

        out.println("Profile ${config.profile}. Input ${input.path}.")
        printReport(scored)
        out.println("Report: ${output.path}")
        val score = scored.score ?: return EXIT_OK
        printScore(score, args.flag(ALLOW_INFO))
        return if (passes(score, args.flag(ALLOW_INFO))) EXIT_OK else EXIT_FAILED
    }

    // ---------------------------------------------------------------------------------------------
    // diff

    private fun diffCommand(args: CliArgs): Int {
        val a = readReport(existingFile(args.required("a"), "--a"))
        val b = readReport(existingFile(args.required("b"), "--b"))
        val diff = ReportDiff.diff(a, b)
        args.value("out")?.let { writeAtomic(resolve(it), DiffJson.encode(diff)) }
        if (diff.same) {
            out.println("The reports give the same incidents and the same analyzer findings.")
            return EXIT_OK
        }
        out.println(
            "Only in A: ${diff.onlyA.size}. Only in B: ${diff.onlyB.size}. " +
                "Changed: ${diff.changed.size}. Analyzers changed: ${diff.analyzers.size}.",
        )
        printBounded("Only in A", diff.onlyA.map(::describe))
        printBounded("Only in B", diff.onlyB.map(::describe))
        printBounded("Changed", diff.changed.map { "${describe(it.a)} -> ${it.changes.joinToString(", ")}" })
        printBounded(
            "Analyzers",
            diff.analyzers.map { "${it.id}: v${it.versionA ?: "-"} ${it.findingsA} findings, v${it.versionB ?: "-"} ${it.findingsB} findings" },
        )
        return EXIT_FAILED
    }

    // ---------------------------------------------------------------------------------------------
    // suite

    private fun suiteCommand(args: CliArgs): Int {
        val config = runConfig(args)
        val dir = existingDir(args.required("dir"), "--dir")
        val outDir = resolve(args.required("out"))
        val defaultExpected = args.value("expected")?.let { readExpected(existingFile(it, "--expected")) }
        val listed = dir.listFiles() ?: throw InputException("The folder ${dir.path} cannot be listed.")
        val fixtures = listed.filter { it.isFile && inputKind(it.name) != null }.sortedBy { it.name }
        if (fixtures.isEmpty()) throw InputException("The folder ${dir.path} has no replay input.")
        if (fixtures.size > MAX_FIXTURES) throw InputException("The folder ${dir.path} has more than $MAX_FIXTURES inputs.")

        var failed = 0
        for (fixture in fixtures) {
            val base = baseName(fixture.name)
            val ok = try {
                val own = File(dir, "$base$EXPECTED_SUFFIX")
                val expected = if (own.isFile) readExpected(own) else defaultExpected
                val report = replay(config, fixture).let { r -> expected?.let { ExpectedScoring.scored(r, it) } ?: r }
                writeAtomic(File(outDir, "$base$REPORT_SUFFIX"), ReportJson.encode(report))
                val score = report.score
                val pass = score == null || passes(score, args.flag(ALLOW_INFO))
                out.println("${if (pass) "PASS" else "FAIL"} $base: ${counts(report)}")
                if (score != null && !pass) printScore(score, args.flag(ALLOW_INFO))
                pass
            } catch (e: InputException) {
                out.println("FAIL $base: ${e.message}")
                false
            } catch (e: UsageException) {
                out.println("FAIL $base: ${e.message}")
                false
            }
            if (!ok) failed++
        }
        out.println("${fixtures.size - failed} of ${fixtures.size} inputs passed. Reports: ${outDir.path}")
        return if (failed == 0) EXIT_OK else EXIT_FAILED
    }

    // ---------------------------------------------------------------------------------------------
    // Shared steps

    /** What `run` and `suite` share: the data to run with, the selection and the checked profile. */
    private class RunConfig(val parts: ReplayParts, val selection: ReplaySelection, val profile: String)

    private fun runConfig(args: CliArgs): RunConfig {
        val root = existingDir(args.value("root") ?: ".", "--root")
        val profile = checkProfile(root, args.required("profile"))
        checkBaseline(args.value("baseline-days"))
        val pins = args.value("analyzers")?.let(::parsePins).orEmpty()
        val sims = args.value("sims")?.let(::parseSims).orEmpty()
        val selection = try {
            ReplaySelection(analyzers = pins, sims = sims)
        } catch (e: IllegalArgumentException) {
            throw UsageException(e.message.orEmpty())
        }
        val assetRoots = (args.value("assets")?.let(::splitList) ?: DEFAULT_ASSET_DIRS).map { path ->
            val dir = File(path).let { if (it.isAbsolute) it else File(root, path) }
            if (!dir.isDirectory) throw UsageException("The asset folder ${dir.path} does not exist.")
            dir
        }
        val archive = args.value("archive")?.let { existingDir(it, "--archive") }
        val parts = ReplayParts.fromDirectories(assetRoots, archivedDescriptor = { id, version -> archived(archive, id, version) })
        return RunConfig(parts, selection, profile)
    }

    private fun replay(config: RunConfig, input: File): ReplayReport {
        val source = sourceFor(input)
        val result = try {
            runBlocking { ReplayEngine(config.parts).run(source, config.selection) }
        } catch (e: ReplayException) {
            throw InputException("The replay of ${input.path} stopped: ${e.message}")
        }
        return ReplayReport.of(result)
    }

    /** The source that reads [file], chosen by its file name. */
    private fun sourceFor(file: File): ReplaySource = when (inputKind(file.name)) {
        InputKind.NDJSON -> NdjsonEventSource({ file.reader(Charsets.UTF_8) }, LINE_DECODER)
        InputKind.DELIMITED -> DelimitedEventSource({ file.inputStream() })
        // A developer export zip holds the recorder database; an evidence bundle holds records.
        InputKind.BUNDLE -> if (DevExportReader.isDevExportZip(file)) {
            DevExportEventSource(file)
        } else {
            BundleEventSource({ file.inputStream() })
        }
        InputKind.DEVEXPORT -> DevExportEventSource(file)
        InputKind.QMDL -> throw UsageException(
            "A QMDL file is not read directly. Decode it with the bridge host decoder, a profile and an F3 map. " +
                "Then give the event stream (.pb) to --in.",
        )
        null -> throw UsageException(
            "The input type of ${file.name} is not known. " +
                "Give .jsonl or .ndjson, .pb, a recorder export .zip, a developer export .zip or its recorder.sqlite.",
        )
    }

    /** Checks that [id] names a device profile of the repository and returns `id v<version>`. */
    private fun checkProfile(root: File, id: String): String {
        if (!PROFILE_ID.matches(id)) throw UsageException("Not a profile ID: $id")
        val file = File(root, "$PROFILE_DIR/$id.json")
        if (!file.isFile) throw UsageException("There is no device profile $id in ${File(root, PROFILE_DIR).path}.")
        val obj = try {
            Json.parseToJsonElement(readBounded(file, MAX_PROFILE_CHARS)) as? JsonObject
        } catch (e: SerializationException) {
            null
        } catch (e: IllegalArgumentException) {
            null
        } ?: throw InputException("The device profile ${file.path} is not a JSON object.")
        val named = (obj["profile"] as? JsonPrimitive)?.takeIf { it.isString }?.content
        if (named != id) throw InputException("The device profile ${file.path} names the profile $named, not $id.")
        val version = (obj["version"] as? JsonPrimitive)?.takeIf { !it.isString }?.intOrNull
            ?: throw InputException("The device profile ${file.path} has no version.")
        return "$id v$version"
    }

    /** Only a replay without a baseline (`0`) is possible: the replay engine reads every baseline as unknown. */
    private fun checkBaseline(value: String?) {
        if (value == null || value == "0") return
        if (value.all(Char::isDigit)) {
            throw UsageException("Only --baseline-days 0 is possible. The replay starts with no baseline.")
        }
        throw UsageException(
            "A baseline seed file is not possible yet. The replay engine reads every baseline as unknown. Use --baseline-days 0.",
        )
    }

    private fun parsePins(text: String): List<AnalyzerPin> = splitList(text).map { item ->
        try {
            AnalyzerPin.parse(item)
        } catch (e: IllegalArgumentException) {
            throw UsageException(e.message.orEmpty())
        }
    }

    private fun parseSims(text: String): Set<Int> = splitList(text).mapTo(LinkedHashSet()) { item ->
        val slot = item.toIntOrNull()
        if (slot == null || slot < 0 || slot >= ReplaySelection.MAX_SIM_SLOTS) {
            throw UsageException("A SIM slot is a number from 0 to ${ReplaySelection.MAX_SIM_SLOTS - 1}: $item")
        }
        slot
    }

    private fun splitList(text: String): List<String> {
        val items = text.split(',').map { it.trim() }
        if (items.any { it.isEmpty() }) throw UsageException("A list has an empty item: $text")
        return items
    }

    /** The text of `<archive>/<id>@<version>.yaml`, or null when it is not there. */
    private fun archived(archive: File?, id: String, version: Int): String? {
        val file = File(archive ?: return null, "$id@$version.yaml")
        if (!file.isFile) return null
        return try {
            readBounded(file, ReplayParts.MAX_FILE_BYTES + 1)
        } catch (e: InputException) {
            throw UncheckedIOException(IOException(e.message))
        }
    }

    private fun readExpected(file: File): ExpectedFile = try {
        ExpectedScoring.parse(readBounded(file, ExpectedScoring.MAX_TEXT_CHARS + 1))
    } catch (e: ExpectedFileException) {
        throw InputException("The expected file ${file.path} is not valid: ${e.message}")
    }

    private fun readReport(file: File): ReplayReport = try {
        ReportJson.decode(readBounded(file, ReportJson.MAX_TEXT_CHARS + 1))
    } catch (e: ReportFormatException) {
        throw InputException("The report ${file.path} is not valid: ${e.message}")
    }

    /**
     * True when [score] passes. With [allowInfo], Info incidents that the expected file does not
     * name do not fail the check. Missing incidents, unexpected higher verdicts and broken limits
     * always fail it.
     */
    private fun passes(score: ReportScore, allowInfo: Boolean): Boolean {
        if (!allowInfo) return score.passed
        return score.missing.isEmpty() && score.limitViolations.isEmpty() &&
            score.unexpected.none { it.verdict != ReportKeys.INFO }
    }

    // ---------------------------------------------------------------------------------------------
    // Output

    private fun printReport(report: ReplayReport) {
        out.println("Replayed ${report.eventsReplayed} events. ${counts(report)}")
        printBounded("Problems", report.problems)
    }

    private fun counts(report: ReplayReport): String {
        val by = report.incidents.groupingBy { it.verdict }.eachCount()
        return "Incidents: ${report.incidents.size} (Threat ${by[ReportKeys.LIKELY_ATTACK] ?: 0}, " +
            "Suspicious ${by[ReportKeys.WORTH_A_LOOK] ?: 0}, Info ${by[ReportKeys.INFO] ?: 0})."
    }

    private fun printScore(score: ReportScore, allowInfo: Boolean) {
        out.println(
            "Score: ${if (passes(score, allowInfo)) "passed" else "failed"}. " +
                "Precision ${score.precision ?: "-"}, recall ${score.recall ?: "-"}, false positives ${score.falsePositives}.",
        )
        printBounded("Missing", score.missing.map { "SIM ${it.sim} ${it.type} ${it.verdict} gates ${it.gatesFired.sorted()}" })
        val unexpected = if (allowInfo) score.unexpected.filter { it.verdict != ReportKeys.INFO } else score.unexpected
        printBounded("Unexpected", unexpected.map(::describe))
        printBounded("Limits", score.limitViolations)
    }

    private fun describe(i: ReportIncident): String =
        "SIM ${i.sims.joinToString(",")} ${i.type} ${i.verdict} gates ${i.gates} at ${i.range.startMs}"

    /** Prints a heading and at most [MAX_LINES] items, then the number left out. */
    private fun printBounded(heading: String, items: List<String>) {
        if (items.isEmpty()) return
        out.println("$heading:")
        items.take(MAX_LINES).forEach { out.println("  $it") }
        if (items.size > MAX_LINES) out.println("  And ${items.size - MAX_LINES} more.")
    }

    private fun usageError(message: String): Int {
        err.println(message)
        err.println("Run the command help to see the commands and options.")
        return EXIT_USAGE
    }

    private fun inputError(message: String): Int {
        err.println(message)
        return EXIT_USAGE
    }

    // ---------------------------------------------------------------------------------------------
    // Files

    private fun resolve(path: String): File = File(path).let { if (it.isAbsolute) it else File(cwd, path) }

    private fun existingFile(path: String, option: String): File {
        val file = resolve(path)
        if (!file.isFile) throw UsageException("The file of $option does not exist: ${file.path}")
        return file
    }

    private fun existingDir(path: String, option: String): File {
        val dir = resolve(path)
        if (!dir.isDirectory) throw UsageException("The folder of $option does not exist: ${dir.path}")
        return dir
    }

    /** Reads at most [maxChars] characters of [file]. A longer file then fails its parser's size check. */
    private fun readBounded(file: File, maxChars: Int): String = try {
        file.reader(Charsets.UTF_8).use { reader ->
            val text = StringBuilder()
            val buffer = CharArray(BUFFER_CHARS)
            while (text.length < maxChars) {
                val read = reader.read(buffer, 0, minOf(buffer.size, maxChars - text.length))
                if (read < 0) break
                text.append(buffer, 0, read)
            }
            text.toString()
        }
    } catch (e: IOException) {
        throw InputException("The file ${file.path} cannot be read: ${e.message}")
    }

    /** Writes [text] to a temporary file next to [target], then moves it over [target]. */
    private fun writeAtomic(target: File, text: String) {
        val parent = target.absoluteFile.parentFile
            ?: throw InputException("The file ${target.path} has no folder.")
        if (!parent.isDirectory && !parent.mkdirs()) throw InputException("The folder ${parent.path} cannot be made.")
        val temp = File(parent, "${target.name}.tmp")
        try {
            temp.writeText(text, Charsets.UTF_8)
            try {
                Files.move(temp.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
            } catch (e: AtomicMoveNotSupportedException) {
                Files.move(temp.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING)
            }
        } catch (e: IOException) {
            temp.delete()
            throw InputException("The file ${target.path} cannot be written: ${e.message}")
        }
    }

    /** An input that cannot be read or written. The message says which one and why. */
    private class InputException(message: String) : Exception(message)

    /** The kinds of input that the command line reads. */
    internal enum class InputKind { NDJSON, DELIMITED, BUNDLE, DEVEXPORT, QMDL }

    companion object {
        const val EXIT_OK: Int = 0
        const val EXIT_FAILED: Int = 1
        const val EXIT_USAGE: Int = 2

        /** The asset folders of the analyzers, the baseline names, the incident cards and the rules. */
        val DEFAULT_ASSET_DIRS: List<String> = listOf("core/detection/src/main/assets", "core/correlation/src/main/assets")

        /** The device profiles, from the repository root. */
        const val PROFILE_DIR: String = "profiles/src/main/assets/devices"

        const val EXPECTED_SUFFIX: String = ".expected.json"
        const val REPORT_SUFFIX: String = ".report.json"
        const val MAX_FIXTURES: Int = 1_000
        private const val MAX_LINES = 20
        private const val MAX_PROFILE_CHARS = 1024 * 1024
        private const val BUFFER_CHARS = 64 * 1024
        private const val ALLOW_INFO = "allow-info"
        private val PROFILE_ID = Regex("[a-z0-9][a-z0-9-]{0,63}")

        private val RUN_FLAGS = setOf(ALLOW_INFO)
        private val SHARED_OPTIONS = setOf("profile", "analyzers", "baseline-days", "expected", "root", "assets", "archive", "sims", "out")
        private val RUN_OPTIONS = SHARED_OPTIONS + "in"
        private val SUITE_OPTIONS = SHARED_OPTIONS + "dir"
        private val DIFF_OPTIONS = setOf("a", "b", "out")

        /** The proto3 JSON line reader: an event line gives one event, a fixture context line none. */
        private val LINE_DECODER = EventLineDecoder { line -> FixtureReader.parseEvents(line).events.singleOrNull() }

        private val INPUT_SUFFIXES: List<Pair<String, InputKind>> = listOf(
            ".events.jsonl" to InputKind.NDJSON,
            ".jsonl" to InputKind.NDJSON,
            ".ndjson" to InputKind.NDJSON,
            ".events.pb" to InputKind.DELIMITED,
            ".pb" to InputKind.DELIMITED,
            ".zip" to InputKind.BUNDLE,
            ".sqlite" to InputKind.DEVEXPORT,
            ".qmdl" to InputKind.QMDL,
        )

        /** The kind of input that [name] is, by its suffix, or null when it is no known input. */
        internal fun inputKind(name: String): InputKind? {
            val lower = name.lowercase()
            return INPUT_SUFFIXES.firstOrNull { lower.endsWith(it.first) }?.second
        }

        /** [name] without its input suffix, for the names of the expected and report files. */
        internal fun baseName(name: String): String {
            val lower = name.lowercase()
            val suffix = INPUT_SUFFIXES.firstOrNull { lower.endsWith(it.first) }?.first ?: return name
            return name.dropLast(suffix.length)
        }

        val USAGE: String = """
            Usage: replayCli --args="<command> <options>"

            run    --in <events.jsonl|events.pb|export.zip|recorder.sqlite> --profile <id> --out <report.json>
                   [--analyzers id@version,id] [--baseline-days 0] [--expected <expected.json>] [--allow-info]
                   [--sims 0,1] [--root <folder>] [--assets <folder>,<folder>] [--archive <folder>]
            diff   --a <report.json> --b <report.json> [--out <diff.json>]
            suite  --dir <folder> --profile <id> --out <folder> [--expected <expected.json>] [--allow-info]
                   [--analyzers ...] [--baseline-days 0] [--sims ...] [--root ...] [--assets ...] [--archive ...]

            A suite replays every input in the folder. An input <name> uses <name>.expected.json when it is there,
            else the file of --expected. Exit code 0 is success, 1 is a failed check, 2 is a bad command or input.
        """.trimIndent()
    }
}
