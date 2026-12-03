package dev.nightjar.mast.downloader.model

/**
 * Turns a job into targets. Every host and path comes from the allow-list templates, filled with
 * validated values. A job that the allow-list cannot serve gives an empty list.
 */
public class JobUrls(private val allowList: AllowList) {

    /** The requests for [job]. */
    public fun targetsFor(job: DownloadJob): List<DownloadTarget> = when (job) {
        is ManifestJob -> manifest(job)
        is RegionFileJob -> regionFile(job)
    }

    private fun manifest(job: ManifestJob): List<DownloadTarget> {
        val host = allowList.hostFor(job.kind) ?: return emptyList()
        val template = host.templatesFor(job.kind)
            .firstOrNull { it.text.endsWith(SIGNATURE_SUFFIX) == job.signature } ?: return emptyList()
        val path = template.fill(emptyMap()) ?: return emptyList()
        return listOf(DownloadTarget(host.host, path, job.kind, null))
    }

    private fun regionFile(job: RegionFileJob): List<DownloadTarget> {
        val host = allowList.hostFor(job.kind) ?: return emptyList()
        val template = host.templatesFor(job.kind).firstOrNull() ?: return emptyList()
        val path = template.fill(mapOf("region" to job.regionId, "build" to job.build)) ?: return emptyList()
        return listOf(DownloadTarget(host.host, path, job.kind, job.regionId))
    }

    private companion object {
        const val SIGNATURE_SUFFIX = ".sig"
    }
}
