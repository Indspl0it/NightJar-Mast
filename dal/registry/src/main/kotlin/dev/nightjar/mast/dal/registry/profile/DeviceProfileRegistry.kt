package dev.nightjar.mast.dal.registry.profile

import dev.nightjar.mast.dal.registry.lint.LintRule
import dev.nightjar.mast.dal.registry.lint.LintSource
import dev.nightjar.mast.dal.registry.lint.ProfileLinter

/**
 * Picks the device profile for the running phone and owns the research-mode override.
 *
 * - Without an override (or with research mode off) the automatic match of [ProfileMatcher] over
 *   the accepted bundled profiles applies.
 * - With research mode on, a saved override applies when it still passes every check. An override
 *   that fails is not used, the automatic match applies, and the reason goes to
 *   [ProfileSelection.problems].
 * - A new override is accepted only with research mode on, and only after the profile passes the
 *   schema checks and the linter. A refused override changes nothing.
 * - An import is linted together with the accepted bundled profiles and F3 maps, so it must name a
 *   usable F3 map and must not reuse a bundled profile id. It is refused when the linter reports
 *   any error for it, except an overlap with a bundled match block: an import is an explicit
 *   override, not a match candidate, so it may select the same phone as a bundled profile. A saved
 *   import is linted again on each read.
 * - An imported profile must have empty `nv_allowlist` and `backup_partitions` lists: only signed
 *   bundled profiles can allow modem setting writes. A saved import is checked again on each read.
 *
 * The bundled profiles are scanned once, on first use. All methods are safe to call from several
 * threads.
 */
class DeviceProfileRegistry(
    private val loader: DeviceProfileLoader,
    private val linter: ProfileLinter,
    private val overrideStore: ProfileOverrideStore,
) {
    private val lock = Any()
    private var cachedReport: ProfileLoadReport? = null

    /** The result of the scan of the bundled profiles. */
    fun bundled(): ProfileLoadReport = synchronized(lock) {
        cachedReport ?: loader.load().also { cachedReport = it }
    }

    /** Picks the profile for [identity]. A saved override applies only when [researchMode] is true. */
    fun select(identity: DeviceIdentity, researchMode: Boolean): ProfileSelection {
        return synchronized(lock) {
            val report = bundled()
            val problems = report.problems.toMutableList()
            val saved = loadSavedOverride(problems)
            if (researchMode && saved != null) {
                val applied = applySaved(saved, report, problems)
                if (applied != null) {
                    return ProfileSelection(applied.first, applied.second, overrideSaved = true, problems = problems)
                }
            }
            val matched = ProfileMatcher.match(identity, report.accepted)
            val origin = if (matched != null) ProfileSelection.Origin.MATCHED else ProfileSelection.Origin.NO_MATCH
            ProfileSelection(matched, origin, overrideSaved = saved != null, problems = problems)
        }
    }

    /**
     * Saves bundled profile [profileId] as the override. Refused unless [researchMode] is true and
     * the profile was accepted. For a rejected profile the refusal carries its problems.
     */
    fun overrideWithBundled(profileId: String, researchMode: Boolean): OverrideResult {
        return synchronized(lock) {
            if (!researchMode) return refused(BUNDLED_LABEL, RESEARCH_MODE_OFF)
            val report = bundled()
            val loaded = report.accepted.firstOrNull { it.profile.profile == profileId }
            if (loaded == null) {
                val file = "${DeviceProfileLoader.DEVICES_DIR}/$profileId.json"
                val rejected = report.rejected.firstOrNull { it.file == file }
                return rejected?.let { OverrideResult.Refused(it.problems) }
                    ?: refused(BUNDLED_LABEL, "No bundled profile has this id.")
            }
            save(ProfileOverride.Bundled(profileId), loaded)
        }
    }

    /**
     * Checks the imported profile file [bytes] and, when it passes, saves it as the override.
     * Refused unless [researchMode] is true. A failing file is refused with the linter messages.
     */
    fun overrideWithImport(bytes: ByteArray, researchMode: Boolean): OverrideResult {
        return synchronized(lock) {
            if (!researchMode) return refused(IMPORTED_LABEL, RESEARCH_MODE_OFF)
            when (val checked = checkImported(bytes)) {
                is Checked.Ok -> save(ProfileOverride.Imported(bytes.copyOf()), checked.profile)
                is Checked.Bad -> OverrideResult.Refused(checked.problems)
            }
        }
    }

    /** Removes the override. Returns false when the store failed; the old override may then remain. */
    fun clearOverride(): Boolean = synchronized(lock) {
        try {
            overrideStore.clear()
            true
        } catch (e: Exception) {
            false
        }
    }

    private fun save(override: ProfileOverride, loaded: LoadedProfile): OverrideResult {
        val label = if (override is ProfileOverride.Imported) IMPORTED_LABEL else BUNDLED_LABEL
        return try {
            overrideStore.save(override)
            OverrideResult.Applied(loaded)
        } catch (e: Exception) {
            refused(label, "The override could not be saved (${e.javaClass.simpleName}).")
        }
    }

    private fun loadSavedOverride(problems: MutableList<ProfileProblem>): ProfileOverride? = try {
        overrideStore.load()
    } catch (e: Exception) {
        val reason = e.javaClass.simpleName
        val message = "The saved override could not be read ($reason). Automatic matching is used."
        problems += ProfileProblem(STORE_LABEL, "", message)
        null
    }

    private fun applySaved(
        saved: ProfileOverride,
        report: ProfileLoadReport,
        problems: MutableList<ProfileProblem>,
    ): Pair<LoadedProfile, ProfileSelection.Origin>? = when (saved) {
        is ProfileOverride.Bundled -> {
            val loaded = report.accepted.firstOrNull { it.profile.profile == saved.profileId }
            if (loaded == null) {
                val message = "The selected bundled profile is not available. Automatic matching is used."
                problems += ProfileProblem(BUNDLED_LABEL, "", message)
                null
            } else {
                loaded to ProfileSelection.Origin.OVERRIDE_BUNDLED
            }
        }

        is ProfileOverride.Imported -> when (val checked = checkImported(saved.bytes)) {
            is Checked.Ok -> checked.profile to ProfileSelection.Origin.OVERRIDE_IMPORTED

            is Checked.Bad -> {
                problems += checked.problems
                val message = "The imported profile does not pass the checks. Automatic matching is used."
                problems += ProfileProblem(IMPORTED_LABEL, "", message)
                null
            }
        }
    }

    private fun checkImported(bytes: ByteArray): Checked {
        if (bytes.size > DeviceProfileParser.MAX_PROFILE_BYTES) {
            val message = "The file is larger than ${DeviceProfileParser.MAX_PROFILE_BYTES} bytes."
            return Checked.Bad(listOf(ProfileProblem(IMPORTED_LABEL, "", message)))
        }
        val profile = when (val parsed = DeviceProfileParser.parse(IMPORTED_LABEL, bytes)) {
            is ProfileParseResult.Parsed -> parsed.profile
            is ProfileParseResult.Invalid -> return Checked.Bad(parsed.problems)
        }
        val radioProblems = importRadioProblems(profile)
        if (radioProblems.isNotEmpty()) return Checked.Bad(radioProblems)
        // The linter wants the file name to be the profile id; the folder keeps it apart from bundled files.
        val candidate = LintSource("$IMPORT_FOLDER/${profile.profile}.json", bytes)
        val report = bundled()
        return when (val outcome = runLint(linter, report.lintProfiles + candidate, report.lintMaps)) {
            is LintOutcome.Crashed -> Checked.Bad(listOf(ProfileProblem(IMPORTED_LABEL, "", outcome.message)))

            is LintOutcome.Done -> {
                val problems = outcome.problemsFor(candidate.name, IMPORTED_LABEL, IMPORT_EXEMPT_RULES)
                if (problems.isEmpty()) Checked.Ok(LoadedProfile(IMPORTED_LABEL, profile)) else Checked.Bad(problems)
            }
        }
    }

    /**
     * Radio safety: only signed bundled profiles may allow modem setting writes or name backup
     * partitions. An imported profile with either list not empty is refused.
     */
    private fun importRadioProblems(profile: DeviceProfile): List<ProfileProblem> {
        val problems = ArrayList<ProfileProblem>()
        if (profile.nvAllowList.isNotEmpty()) {
            val message = "An imported profile cannot allow modem setting writes. Make the nv_allowlist list empty."
            problems += ProfileProblem(IMPORTED_LABEL, "/nv_allowlist", message)
        }
        if (profile.backupPartitions.isNotEmpty()) {
            val message = "An imported profile cannot name backup partitions. Make the backup_partitions list empty."
            problems += ProfileProblem(IMPORTED_LABEL, "/backup_partitions", message)
        }
        return problems
    }

    private fun refused(label: String, message: String): OverrideResult.Refused =
        OverrideResult.Refused(listOf(ProfileProblem(label, "", message)))

    private sealed interface Checked {
        class Ok(val profile: LoadedProfile) : Checked
        class Bad(val problems: List<ProfileProblem>) : Checked
    }

    companion object {
        /** The file label of an imported profile in problems and in [LoadedProfile.file]. */
        const val IMPORTED_LABEL: String = "imported profile"

        /** The file label of a bundled-profile override in problems. */
        const val BUNDLED_LABEL: String = "selected profile"

        /** The file label of the override store in problems. */
        const val STORE_LABEL: String = "override setting"

        private const val IMPORT_FOLDER = "imported"

        /** One import is linted at a time, so an overlap error of the import is always with a bundled profile. */
        private val IMPORT_EXEMPT_RULES = setOf(LintRule.OVERLAPPING_MATCH)
        private const val RESEARCH_MODE_OFF = "Research mode is off. Set research mode to on to select a profile."
    }
}
