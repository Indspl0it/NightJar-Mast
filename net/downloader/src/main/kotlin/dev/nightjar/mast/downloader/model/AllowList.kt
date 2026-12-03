package dev.nightjar.mast.downloader.model

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

/** The job kinds that exist: the map region manifest and the map region files. */
public enum class JobKind(internal val wireName: String, public val purpose: String) {
    /** The signed list of map regions and its signature. */
    Manifest("manifest", "map region list"),

    /** One map region file. */
    RegionFile("region_file", "map region file"),
}

/** One allowed host with the path templates it may serve and the query keys whose values are secret. */
public class AllowedHost internal constructor(
    public val host: String,
    private val templates: Map<JobKind, List<PathTemplate>>,
    public val secretQueryKeys: Set<String>,
) {
    /** The templates this host serves for [kind]. */
    public fun templatesFor(kind: JobKind): List<PathTemplate> = templates[kind].orEmpty()

    /** True when [path] matches one of this host's templates. */
    public fun allowsPath(path: String): Boolean = templates.values.any { list -> list.any { it.matches(path) } }
}

/** The host allow-list, loaded from `allowlist.json`. It is the only source of hosts and paths. */
public class AllowList private constructor(public val hosts: List<AllowedHost>) {

    /** The host that serves [kind], or null when none does. */
    public fun hostFor(kind: JobKind): AllowedHost? = hosts.firstOrNull { it.templatesFor(kind).isNotEmpty() }

    /** True only when [host] is listed and [path] matches one of its templates. The host compare is exact. */
    public fun allows(host: String, path: String): Boolean =
        hosts.firstOrNull { it.host.equals(host, ignoreCase = true) }?.allowsPath(path) == true

    @Serializable
    private class Doc(val schema: Int, val hosts: List<HostDoc>)

    @Serializable
    private class HostDoc(
        val host: String,
        val secretQueryKeys: List<String> = emptyList(),
        val templates: List<TemplateDoc>,
    )

    @Serializable
    private class TemplateDoc(val job: String, val path: String)

    public companion object {
        public const val SCHEMA_VERSION: Int = 1
        private val dnsName = Regex("[a-z0-9]([a-z0-9-]*[a-z0-9])?(\\.[a-z0-9]([a-z0-9-]*[a-z0-9])?)+")
        private val json = Json { ignoreUnknownKeys = false }

        /**
         * Parses allow-list JSON. Returns null for any defect: bad JSON, wrong schema, a host that is
         * not a plain lower-case DNS name (no port, no user info, no IP address), an unknown job
         * kind, a bad template, or a host listed twice.
         */
        public fun parse(text: String): AllowList? {
            val doc = runCatching { json.decodeFromString(Doc.serializer(), text) }.getOrNull() ?: return null
            if (doc.schema != SCHEMA_VERSION) return null
            val seen = mutableSetOf<String>()
            val hosts = doc.hosts.map { h ->
                if (!dnsName.matches(h.host) || h.host.all { it.isDigit() || it == '.' }) return null
                if (!seen.add(h.host)) return null
                if (h.secretQueryKeys.any { it.isBlank() }) return null
                val byKind = linkedMapOf<JobKind, MutableList<PathTemplate>>()
                for (t in h.templates) {
                    val kind = JobKind.entries.firstOrNull { it.wireName == t.job } ?: return null
                    val template = PathTemplate.parse(t.path) ?: return null
                    byKind.getOrPut(kind) { mutableListOf() } += template
                }
                AllowedHost(h.host, byKind, h.secretQueryKeys.toSet())
            }
            if (hosts.isEmpty()) return null
            return AllowList(hosts)
        }
    }
}
