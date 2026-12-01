package dev.nightjar.mast.dal.registry.cli

import dev.nightjar.mast.dal.registry.lint.LintSource
import dev.nightjar.mast.dal.registry.lint.ProfileLinter
import java.io.File
import java.io.IOException
import java.io.PrintStream
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import kotlin.system.exitProcess

/** The exit codes of `nightjar-probe.jar`. */
object ExitCodes {
    /** The draft was written and it lints with no error. */
    const val OK: Int = 0

    /** The draft was written, but the linter found errors. */
    const val LINT_ERRORS: Int = 1

    /** The command line is wrong, or the F3 maps cannot be read. */
    const val USAGE: Int = 2

    /** adb, the phone, root or the service start failed, or the draft could not be read. */
    const val DEVICE: Int = 3

    /** The phone could not make the draft, or the CLI refuses it (for example an untrusted bridge). */
    const val REFUSED: Int = 4

    /** The draft did not finish in time. */
    const val TIMEOUT: Int = 5
}

/**
 * The command-line options.
 *
 * @property out the draft profile file to write. The full draft with the probe evidence goes next
 *   to it as `<name>.probe.json`.
 */
data class CliOptions(
    val out: File,
    val serial: String?,
    val adbPath: String,
    val packageName: String,
    val mapsDir: File?,
    val timeoutSeconds: Long,
) {
    companion object {
        const val DEFAULT_PACKAGE: String = "dev.nightjar.mast"
        const val DEFAULT_TIMEOUT_S: Long = 180L
        const val MAX_TIMEOUT_S: Long = 1800L
        private val SERIAL = Regex("[A-Za-z0-9._:-]{1,64}")
        private val PACKAGE = Regex("[A-Za-z][A-Za-z0-9_]*(\\.[A-Za-z][A-Za-z0-9_]*)+")

        /** The options of [args], or the problem in words. */
        fun parse(args: List<String>): Result<CliOptions> {
            var out: String? = null
            var serial: String? = null
            var adb = "adb"
            var pkg = DEFAULT_PACKAGE
            var maps: String? = null
            var timeout = DEFAULT_TIMEOUT_S
            var i = 0
            fun value(name: String): String {
                if (i + 1 >= args.size) throw IllegalArgumentException("$name needs a value.")
                i += 1
                return args[i]
            }
            return runCatching {
                while (i < args.size) {
                    when (val arg = args[i]) {
                        "--out" -> out = value(arg)
                        "--serial", "-s" -> serial = value(arg)
                        "--adb" -> adb = value(arg)
                        "--package" -> pkg = value(arg)
                        "--maps" -> maps = value(arg)
                        "--timeout" -> timeout = value(arg).toLongOrNull()
                            ?: throw IllegalArgumentException("--timeout needs a number of seconds.")
                        else -> throw IllegalArgumentException("Unknown option: $arg")
                    }
                    i += 1
                }
                val outPath = out ?: throw IllegalArgumentException("--out is required.")
                require(outPath.isNotBlank()) { "--out needs a file name." }
                val serialValue = serial
                require(serialValue == null || SERIAL.matches(serialValue)) {
                    "The serial has characters that are not allowed."
                }
                require(PACKAGE.matches(pkg)) { "The package name is not valid." }
                require(adb.isNotBlank()) { "--adb needs a path." }
                require(timeout in 1..MAX_TIMEOUT_S) { "--timeout must be from 1 to $MAX_TIMEOUT_S seconds." }
                CliOptions(File(outPath), serialValue, adb, pkg, maps?.let(::File), timeout)
            }
        }

        val USAGE_TEXT: String = """
            Usage: java -jar nightjar-probe.jar --out <draft.json> [options]

            Starts the probe of the NightJar app on a rooted phone, pulls the draft profile
            and lints it. The probe only reads. It never writes to the modem.

            Options:
              --out <file>       Write the draft profile to this file (required).
                                 The full draft with the probe evidence goes to <file>.probe.json.
              --serial <id>      Use the phone with this adb serial.
              --adb <path>       Use this adb program (default: adb from the PATH).
              --package <name>   The app package (default: dev.nightjar.mast).
              --maps <folder>    Lint against the F3 maps in this folder (default: the maps in the jar).
              --timeout <s>      Wait at most this many seconds for the draft (default: 180).

            Exit codes: 0 written and clean, 1 lint errors, 2 usage, 3 phone or adb problem,
            4 draft failed or refused, 5 timeout.
        """.trimIndent()
    }
}

/** What the CLI uses from outside. Tests give fakes. */
class CliDeps(
    val adb: (CliOptions) -> Adb = { ProcessAdb(it.adbPath, it.serial) },
    val waiter: Waiter = Waiter.SYSTEM,
    val linter: ProfileLinter = ProfileLinter(),
    val bundledMaps: () -> Result<List<LintSource>> = MapSources::bundled,
    val out: PrintStream = System.out,
    val err: PrintStream = System.err,
)

/** `java -jar nightjar-probe.jar`: the host probe CLI. */
object ProbeCli {
    @JvmStatic
    fun main(args: Array<String>) {
        exitProcess(run(args.toList(), CliDeps()))
    }

    /** Runs the CLI and returns its exit code. Never throws. */
    fun run(args: List<String>, deps: CliDeps): Int = try {
        runChecked(args, deps)
    } catch (e: IOException) {
        deps.err.println("A file could not be written: ${e.message}")
        ExitCodes.USAGE
    }

    private fun runChecked(args: List<String>, deps: CliDeps): Int {
        if (args.isEmpty() || args.contains("--help") || args.contains("-h")) {
            deps.out.println(CliOptions.USAGE_TEXT)
            return if (args.isEmpty()) ExitCodes.USAGE else ExitCodes.OK
        }
        val options = CliOptions.parse(args).getOrElse {
            deps.err.println(it.message)
            deps.err.println(CliOptions.USAGE_TEXT)
            return ExitCodes.USAGE
        }
        // Read the maps first, so a wrong folder stops the CLI before it starts anything on the phone.
        val maps = (options.mapsDir?.let(MapSources::fromDir) ?: deps.bundledMaps()).getOrElse {
            deps.err.println("The F3 maps cannot be read: ${it.message}")
            return ExitCodes.USAGE
        }
        if (maps.isEmpty()) {
            deps.err.println("No F3 maps found. Pass --maps <folder> with the f3maps folder of the profiles.")
            return ExitCodes.USAGE
        }

        deps.out.println("Starting the probe on the phone. This takes up to ${options.timeoutSeconds} s.")
        val device = DeviceDraft(deps.adb(options), options.packageName, options.timeoutSeconds * MS_PER_S, deps.waiter)
        val pulled = when (val outcome = device.run()) {
            is DeviceOutcome.Stopped -> {
                deps.err.println(outcome.problem.message)
                return outcome.problem.exitCode
            }
            is DeviceOutcome.Pulled -> outcome
        }
        val draft = when (val checked = DraftCheck.check(pulled.status, pulled.draft)) {
            is DraftCheckResult.Refused -> {
                deps.err.println(checked.message)
                return ExitCodes.REFUSED
            }
            is DraftCheckResult.Accepted -> checked.draft
        }

        val profileText = CliJson.write(draft.profile).toByteArray(Charsets.UTF_8)
        writeAtomic(options.out, profileText)
        val evidenceFile = evidenceFileOf(options.out)
        writeAtomic(evidenceFile, draft.document)
        deps.out.println("Wrote the draft profile ${options.out} and the probe evidence $evidenceFile.")
        pulled.status.warnings.forEach { deps.out.println("warning: $it") }

        val report = deps.linter.lint(listOf(LintSource("devices/${draft.profileId}.json", profileText)), maps)
        if (report.isClean) {
            deps.out.println("The draft lints with no error against ${maps.size} F3 map(s).")
            return ExitCodes.OK
        }
        report.errors.forEach { deps.err.println("lint error: $it") }
        deps.err.println("The draft has ${report.errors.size} lint error(s). Fix them before the profile is used.")
        return ExitCodes.LINT_ERRORS
    }

    /** `<name>.probe.json` next to the profile file. */
    fun evidenceFileOf(out: File): File {
        val base = if (out.name.endsWith(".json")) out.name.removeSuffix(".json") else out.name
        return File(out.absoluteFile.parentFile, "$base.probe.json")
    }

    /** Writes through a temporary file in the same folder, so a reader never sees half a file. */
    private fun writeAtomic(target: File, bytes: ByteArray) {
        val dir = target.absoluteFile.parentFile ?: throw IOException("No folder for $target")
        if (!dir.isDirectory && !dir.mkdirs() && !dir.isDirectory) throw IOException("Cannot create the folder $dir")
        val temp = File.createTempFile(".${target.name}.", ".tmp", dir)
        try {
            temp.writeBytes(bytes)
            try {
                Files.move(temp.toPath(), target.absoluteFile.toPath(), StandardCopyOption.ATOMIC_MOVE,
                    StandardCopyOption.REPLACE_EXISTING)
            } catch (_: AtomicMoveNotSupportedException) {
                Files.move(temp.toPath(), target.absoluteFile.toPath(), StandardCopyOption.REPLACE_EXISTING)
            }
        } finally {
            if (temp.exists()) temp.delete()
        }
    }

    private const val MS_PER_S = 1_000L
}
