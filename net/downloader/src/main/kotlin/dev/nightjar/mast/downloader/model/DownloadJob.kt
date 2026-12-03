package dev.nightjar.mast.downloader.model

/**
 * One request a job wants to make: a host and a path, both taken from the allow-list.
 * It carries no query and no body. Only [JobUrls] creates it.
 *
 * @property regionId The region id for the request log, or null for the manifest. A region id is
 *   coarse by design: it names a state or a country, never a place.
 */
public class DownloadTarget internal constructor(
    public val host: String,
    public val path: String,
    public val kind: JobKind,
    public val regionId: String?,
)

/** The typed jobs. There is no other job type, and no job takes a URL or a host. */
public sealed interface DownloadJob {
    public val kind: JobKind
}

/** The signed manifest of the map regions, or its signature file. */
public class ManifestJob private constructor(public val signature: Boolean) : DownloadJob {
    override val kind: JobKind get() = JobKind.Manifest

    public companion object {
        /** The manifest itself. */
        public val MANIFEST: ManifestJob = ManifestJob(signature = false)

        /** The signature file of the manifest. */
        public val SIGNATURE: ManifestJob = ManifestJob(signature = true)
    }
}

/**
 * One map region file: the region [regionId] at [build].
 * Build only with [of]: both values are checked against the allow-list placeholder rules.
 */
public class RegionFileJob private constructor(
    public val regionId: String,
    public val build: String,
) : DownloadJob {
    override val kind: JobKind get() = JobKind.RegionFile

    public companion object {
        /** The job, or null when the region id is not a slug or the build is not 1 to 9 digits. */
        public fun of(regionId: String, build: String): RegionFileJob? {
            if (!PlaceholderKind.Slug.accepts(regionId)) return null
            if (!PlaceholderKind.Digits.accepts(build) || build.length > MAX_BUILD_DIGITS) return null
            return RegionFileJob(regionId, build)
        }

        /** The request auditor treats a run of 10 digits as a possible identifier, so a build has at most 9. */
        public const val MAX_BUILD_DIGITS: Int = 9
    }
}
