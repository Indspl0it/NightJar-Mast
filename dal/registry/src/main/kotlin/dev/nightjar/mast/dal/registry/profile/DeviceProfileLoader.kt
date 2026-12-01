package dev.nightjar.mast.dal.registry.profile

import dev.nightjar.mast.dal.registry.lint.LintError
import dev.nightjar.mast.dal.registry.lint.LintReport
import dev.nightjar.mast.dal.registry.lint.LintRule
import dev.nightjar.mast.dal.registry.lint.LintSource
import dev.nightjar.mast.dal.registry.lint.ProfileLinter

/**
 * A profile file that passed every check.
 *
 * @property file The asset path, for example `devices/example-phone.json`.
 * @property profile The parsed profile.
 */
data class LoadedProfile(val file: String, val profile: DeviceProfile)

/**
 * A profile or F3 map file that is not used.
 *
 * @property file The asset path, for example `devices/example-phone.json` or
 *   `f3maps/example-modem-1.0.json`.
 * @property problems Why it is not used. Never empty.
 */
data class RejectedProfile(val file: String, val problems: List<ProfileProblem>)

/**
 * The result of one scan of the bundled profiles and F3 maps.
 *
 * @property accepted The usable profiles, in file name order. Profile ids are unique: the linter
 *   rejects every file of a repeated id.
 * @property rejected The profile and F3 map files that are not used, in file name order.
 * @property lintProfiles The exact bytes of the accepted profiles. An import is linted together
 *   with them.
 * @property lintMaps The exact bytes of the accepted F3 maps.
 */
data class ProfileLoadReport(
    val accepted: List<LoadedProfile>,
    val rejected: List<RejectedProfile>,
    internal val lintProfiles: List<LintSource> = emptyList(),
    internal val lintMaps: List<LintSource> = emptyList(),
) {
    /** Every problem of every rejected file, for the Health screen. */
    val problems: List<ProfileProblem> get() = rejected.flatMap { it.problems }
}

/**
 * Finds the bundled device profiles (`devices/<name>.json` assets) and F3 maps (`f3maps/<name>.json`) and
 * keeps only the files that pass every check, in this order:
 *
 * 1. The file and its `.sig` file can be read and are within the size limits.
 * 2. The Ed25519 signature matches the exact file bytes. No byte is parsed before this check.
 * 3. A profile is accepted by [DeviceProfileParser] (the schema checks and the typed model).
 * 4. One run of [linter] over the profiles and maps that are left reports no error for the file
 *    (profile id equal to the file name, F3 map present and usable, no overlapping
 *    match, and the other linter rules).
 *
 * A file that fails is left out, so matching continues as if the file were absent, and its problems
 * go to [ProfileLoadReport.rejected] for the Health screen. A missing or bad signing key rejects
 * every file. The loader never throws for bad data.
 *
 * @param verifier The signature check, or null when the APK has no valid data signing key.
 */
class DeviceProfileLoader(
    private val source: ProfileAssetSource,
    private val verifier: DataSignatureVerifier?,
    private val linter: ProfileLinter,
) {

    /** Scans the bundled files once. The result depends only on the asset contents. */
    fun load(): ProfileLoadReport {
        val rejected = ArrayList<RejectedProfile>()
        val maps = verifiedFiles(F3MAPS_DIR, rejected)
        val profiles = verifiedFiles(DEVICES_DIR, rejected).mapNotNull { file ->
            when (val parsed = DeviceProfileParser.parse(file.name, file.bytes)) {
                is ProfileParseResult.Parsed -> ParsedFile(file, parsed.profile)

                is ProfileParseResult.Invalid -> {
                    rejected += RejectedProfile(file.name, parsed.problems)
                    null
                }
            }
        }
        val accepted = ArrayList<LoadedProfile>()
        val acceptedProfiles = ArrayList<LintSource>()
        val acceptedMaps = ArrayList<LintSource>()
        when (val outcome = runLint(linter, profiles.map { it.source }, maps)) {
            is LintOutcome.Crashed -> {
                (maps.map { it.name } + profiles.map { it.source.name }).forEach { name ->
                    rejected += RejectedProfile(name, listOf(ProfileProblem(name, "", outcome.message)))
                }
            }

            is LintOutcome.Done -> {
                maps.forEach { map ->
                    if (outcome.report.isAccepted(map.name)) {
                        acceptedMaps += map
                    } else {
                        rejected += RejectedProfile(map.name, outcome.problemsFor(map.name))
                    }
                }
                profiles.forEach { parsed ->
                    val name = parsed.source.name
                    if (outcome.report.isAccepted(name)) {
                        accepted += LoadedProfile(name, parsed.profile)
                        acceptedProfiles += parsed.source
                    } else {
                        rejected += RejectedProfile(name, outcome.problemsFor(name))
                    }
                }
            }
        }
        return ProfileLoadReport(accepted, rejected.sortedBy { it.file }, acceptedProfiles, acceptedMaps)
    }

    /** Reads every `<name>.json` file of [dir] whose signature matches. Every other file goes to [rejected]. */
    private fun verifiedFiles(dir: String, rejected: MutableList<RejectedProfile>): List<LintSource> {
        val names = source.list(dir)
            .filter { it.endsWith(JSON_SUFFIX) && it.length > JSON_SUFFIX.length }
            .sorted()
        val verified = ArrayList<LintSource>()
        names.forEachIndexed { index, name ->
            val file = "$dir/$name"
            if (index >= MAX_FILES_PER_FOLDER) {
                val message = "There are more than $MAX_FILES_PER_FOLDER files in $dir. This file is not read."
                rejected += RejectedProfile(file, listOf(problem(file, message)))
                return@forEachIndexed
            }
            when (val result = readVerified(file)) {
                is Verified.Ok -> verified += LintSource(file, result.bytes)
                is Verified.Bad -> rejected += RejectedProfile(file, listOf(problem(file, result.message)))
            }
        }
        return verified
    }

    private fun readVerified(file: String): Verified {
        val bytes = when (val read = safeRead(file, DeviceProfileParser.MAX_PROFILE_BYTES)) {
            is AssetRead.Bytes -> read.bytes
            AssetRead.Absent -> return Verified.Bad("The file could not be found.")
            AssetRead.TooLarge -> return Verified.Bad("The file is larger than $MAX_BYTES bytes.")
            is AssetRead.Failed -> return Verified.Bad("The file could not be read (${read.reason}).")
        }
        val signaturePath = file + Ed25519DataVerifier.SIGNATURE_SUFFIX
        val signature = when (val read = safeRead(signaturePath, Ed25519DataVerifier.SIGNATURE_BYTES)) {
            is AssetRead.Bytes -> read.bytes
            AssetRead.Absent -> return Verified.Bad("The signature file is missing.")
            AssetRead.TooLarge -> return Verified.Bad("The signature file is not valid.")
            is AssetRead.Failed -> return Verified.Bad("The signature file could not be read (${read.reason}).")
        }
        val check = verifier
            ?: return Verified.Bad("The data signing key is missing or not valid, so the file cannot be checked.")
        if (signature.size != Ed25519DataVerifier.SIGNATURE_BYTES || !safeVerify(check, bytes, signature)) {
            return Verified.Bad("The signature does not match the file.")
        }
        return Verified.Ok(bytes)
    }

    private fun safeRead(path: String, maxBytes: Int): AssetRead = try {
        source.read(path, maxBytes)
    } catch (e: RuntimeException) {
        AssetRead.Failed(e.javaClass.simpleName)
    }

    private fun safeVerify(check: DataSignatureVerifier, bytes: ByteArray, signature: ByteArray): Boolean = try {
        check.verify(bytes, signature)
    } catch (e: RuntimeException) {
        false
    }

    private fun problem(file: String, message: String): ProfileProblem = ProfileProblem(file, "", message)

    private class ParsedFile(val source: LintSource, val profile: DeviceProfile)

    private sealed interface Verified {
        class Ok(val bytes: ByteArray) : Verified
        class Bad(val message: String) : Verified
    }

    companion object {
        /** The asset folder of the device profiles. */
        const val DEVICES_DIR: String = "devices"

        /** The asset folder of the F3 maps. */
        const val F3MAPS_DIR: String = "f3maps"

        /** At most this many files are read from each folder. Files after this count, in name order, are rejected. */
        const val MAX_FILES_PER_FOLDER: Int = 128

        private const val JSON_SUFFIX = ".json"
        private const val MAX_BYTES = DeviceProfileParser.MAX_PROFILE_BYTES

        /**
         * Makes a loader that checks signatures with the public key in the assets
         * ([Ed25519DataVerifier.PUBLIC_KEY_ASSET]). Without a valid key every file is rejected.
         */
        fun withBundledKey(source: ProfileAssetSource, linter: ProfileLinter): DeviceProfileLoader {
            val keyRead = try {
                source.read(Ed25519DataVerifier.PUBLIC_KEY_ASSET, Ed25519DataVerifier.MAX_KEY_FILE_BYTES)
            } catch (e: RuntimeException) {
                AssetRead.Failed(e.javaClass.simpleName)
            }
            val verifier = (keyRead as? AssetRead.Bytes)?.let {
                Ed25519DataVerifier.fromPublicKeyText(it.bytes.toString(Charsets.UTF_8))
            }
            return DeviceProfileLoader(source, verifier, linter)
        }
    }
}

/** The result of one linter run. */
internal sealed interface LintOutcome {
    /** The linter finished. */
    class Done(val report: LintReport) : LintOutcome {
        /**
         * The errors of [file] as problems, at most [DeviceProfileParser.MAX_PROBLEMS], without the
         * errors of the rules in [ignored].
         */
        fun problemsFor(file: String, label: String = file, ignored: Set<LintRule> = emptySet()): List<ProfileProblem> =
            report.errorsFor(file)
                .filter { it.rule !in ignored }
                .take(DeviceProfileParser.MAX_PROBLEMS)
                .map { it.toProblem(label) }
    }

    /** The linter stopped with an error. Every file of the run must be rejected. */
    class Crashed(val message: String) : LintOutcome
}

/** Runs [linter] and turns a crash into [LintOutcome.Crashed], so a linter bug rejects files, not the app. */
internal fun runLint(linter: ProfileLinter, profiles: List<LintSource>, maps: List<LintSource>): LintOutcome = try {
    LintOutcome.Done(linter.lint(profiles, maps))
} catch (e: RuntimeException) {
    LintOutcome.Crashed("The profile check stopped with an error (${e.javaClass.simpleName}).")
}

private fun LintError.toProblem(label: String): ProfileProblem = ProfileProblem(label, pointer, message)
