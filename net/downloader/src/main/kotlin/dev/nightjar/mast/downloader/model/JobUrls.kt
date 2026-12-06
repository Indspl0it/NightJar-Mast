package dev.nightjar.mast.downloader.model

/**
 * Turns a job into targets. Every host and path comes from the allow-list templates, filled with
 * validated values. A job that the allow-list cannot serve gives an empty list.
 */
public class JobUrls(private val allowList: AllowList) {

    /** The requests for [job]. */
    public fun targetsFor(job: DownloadJob): List<DownloadTarget> = when (job) {
        is TileBoxJob -> tileBox(job)
    }

    private fun tileBox(job: TileBoxJob): List<DownloadTarget> {
        val host = allowList.hostFor(job.kind) ?: return emptyList()
        val template = host.templatesFor(job.kind).firstOrNull() ?: return emptyList()
        val out = ArrayList<DownloadTarget>(job.tileCount.toInt())
        for (x in job.xRange) {
            for (y in job.yRange) {
                val path = template.fill(
                    mapOf("zoom" to job.zoom.toString(), "x" to x.toString(), "y" to y.toString()),
                ) ?: return emptyList()
                out += DownloadTarget(host.host, path, job.kind, GridBox.ofTile(job.zoom, x, y))
            }
        }
        return out
    }
}
