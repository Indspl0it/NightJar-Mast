package dev.nightjar.mast.app.wiring.research

import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import dev.nightjar.mast.research.probe.LintIssue
import dev.nightjar.mast.research.probe.ProfileLinter
import javax.inject.Singleton

/**
 * The structure check of a draft device profile in YAML text. It reads the draft that the probe
 * wizard builds and reports what a reviewer must fix before the draft can become a profile:
 * missing parts, duplicate capabilities, tab characters and text that looks like an identifier.
 */
class DraftProfileLinter : ProfileLinter {

    override fun lint(yaml: String): List<LintIssue> {
        val issues = mutableListOf<LintIssue>()
        if (yaml.length > MAX_CHARS) {
            issues += LintIssue(error = true, message = "The draft is larger than $MAX_CHARS characters.")
            return issues
        }
        val lines = yaml.lines()
        if (lines.any { '\t' in it }) issues += LintIssue(error = true, message = "The draft has a tab character. Use spaces.")
        val topKeys = lines.filter { it.isNotEmpty() && !it[0].isWhitespace() && !it.startsWith("#") && ':' in it }
            .map { it.substringBefore(':').trim() }
        REQUIRED_KEYS.filter { it !in topKeys }.forEach {
            issues += LintIssue(error = true, message = "The draft has no \"$it\" section.")
        }
        topKeys.groupBy { it }.filterValues { it.size > 1 }.keys.forEach {
            issues += LintIssue(error = true, message = "The section \"$it\" appears more than once.")
        }
        if (lines.none { it.trim() == "schema: 1" }) issues += LintIssue(error = true, message = "The draft does not say \"schema: 1\".")
        val ids = lines.mapNotNull { CAPABILITY_ID.matchEntire(it)?.groupValues?.get(1) }
        if (ids.any { it.isBlank() }) issues += LintIssue(error = true, message = "A capability has an empty id.")
        ids.groupBy { it }.filterValues { it.size > 1 }.keys.forEach {
            issues += LintIssue(error = true, message = "The capability \"$it\" appears more than once.")
        }
        if (IDENTIFIER_LIKE.containsMatchIn(yaml)) {
            issues += LintIssue(error = false, message = "The draft has a long digit string. Check that it is not an identifier of a person.")
        }
        return issues
    }

    private companion object {
        const val MAX_CHARS = 200_000
        val REQUIRED_KEYS = listOf("schema", "device", "probe", "capabilities")
        val CAPABILITY_ID = Regex("""\s*- id:\s*"(.*)"\s*""")
        val IDENTIFIER_LIKE = Regex("""\d{14,}""")
    }
}

/** Binds the draft profile linter of the probe wizard. */
@Module
@InstallIn(SingletonComponent::class)
object DraftProfileLinterModule {
    @Provides
    @Singleton
    fun profileLinter(): ProfileLinter = DraftProfileLinter()
}
