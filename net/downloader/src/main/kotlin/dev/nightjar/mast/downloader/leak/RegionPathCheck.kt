package dev.nightjar.mast.downloader.leak

import dev.nightjar.mast.downloader.model.AllowList
import dev.nightjar.mast.downloader.model.JobKind
import dev.nightjar.mast.downloader.model.PlaceholderKind
import dev.nightjar.mast.downloader.model.RegionFileJob

/**
 * Finds the region file of a request and checks it against the active region file jobs. A region
 * file request is one whose host serves the region file templates of the allow-list and whose path
 * matches one of them.
 */
internal class RegionPathCheck(allowList: AllowList) {

    /** The result for one request. */
    sealed interface Result {
        /** The request is not a region file request. */
        data object NotRegionFile : Result

        /** The region and build are an active job. [allowedTokens] are the numbers in them. */
        data class Active(val allowedTokens: Set<String>) : Result

        /** The region and build are not an active job, or they cannot be read. */
        data object NotActive : Result
    }

    private class Template(val host: String, val regex: Regex, val slots: List<String>)

    private val templates: List<Template> = allowList.hosts.flatMap { host ->
        host.templatesFor(JobKind.RegionFile).map { compile(host.host, it.text) }
    }

    /** The result for a request to [host] with the encoded [path]. */
    fun check(host: String, path: String, jobs: ActiveJobs): Result {
        for (template in templates) {
            if (!template.host.equals(host, ignoreCase = true)) continue
            val match = template.regex.matchEntire(path) ?: continue
            val values = template.slots.zip(match.groupValues.drop(1)).toMap()
            val job = values[REGION]?.let { region -> values[BUILD]?.let { RegionFileJob.of(region, it) } }
                ?: return Result.NotActive
            val active = jobs.regionFiles.asSequence().take(ActiveJobs.MAX_JOBS)
                .any { it.regionId == job.regionId && it.build == job.build }
            return if (active) Result.Active(tokensOf(job)) else Result.NotActive
        }
        return Result.NotRegionFile
    }

    private fun tokensOf(job: RegionFileJob): Set<String> {
        val tokens = HashSet<String>()
        for (text in listOf(job.regionId, job.build)) {
            Tokens.decimalRuns(text).forEach { tokens += Tokens.normalize(it) }
            Tokens.hexRuns(text).forEach { tokens += Tokens.normalize(it) }
        }
        return tokens
    }

    private companion object {
        const val REGION = "region"
        const val BUILD = "build"

        val slot = Regex("\\{([a-z][a-z0-9]*):([a-z]+)\\}")

        /** A regex for the template [text]: each slot captures one path part. */
        fun compile(host: String, text: String): Template {
            val pattern = StringBuilder()
            val slots = ArrayList<String>()
            var last = 0
            for (match in slot.findAll(text)) {
                pattern.append(Regex.escape(text.substring(last, match.range.first)))
                val kind = PlaceholderKind.entries.firstOrNull { it.name.equals(match.groupValues[2], ignoreCase = true) }
                pattern.append(if (kind == PlaceholderKind.Digits) "([0-9]+)" else "([^/.]+)")
                slots += match.groupValues[1]
                last = match.range.last + 1
            }
            pattern.append(Regex.escape(text.substring(last)))
            return Template(host, Regex(pattern.toString()), slots)
        }
    }
}
