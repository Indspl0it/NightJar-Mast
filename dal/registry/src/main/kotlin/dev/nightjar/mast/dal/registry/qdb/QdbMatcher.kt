package dev.nightjar.mast.dal.registry.qdb

import dev.nightjar.mast.dal.api.capability.Availability
import dev.nightjar.mast.dal.api.capability.AvailabilityConfidence
import dev.nightjar.mast.dal.api.capability.AvailabilityStatus
import dev.nightjar.mast.dal.api.capability.CapabilityId
import dev.nightjar.mast.dal.api.capability.CapabilityReasons
import dev.nightjar.mast.dal.registry.fallback.F3MapState
import dev.nightjar.mast.dal.registry.probe.tier.DiffEntry
import dev.nightjar.mast.dal.registry.probe.tier.DiffKind
import dev.nightjar.mast.dal.registry.profile.DeviceProfile
import dev.nightjar.mast.dal.registry.profile.QdbRole
import dev.nightjar.mast.dal.registry.profile.QdbSource
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.withTimeout
import java.io.File
import java.io.IOException
import kotlin.coroutines.cancellation.CancellationException

/**
 * The bridge calls that the qdb match needs. All of them are read-only for the modem: the bridge
 * reads the database file and loads it into its own decoder.
 */
interface QdbBridge {
    /**
     * Copies the database file at [path] on [source] into [target], read-only. Returns false when
     * the file is missing, cannot be read or is larger than [maxBytes].
     */
    suspend fun extract(source: QdbSource, path: String, target: File, maxBytes: Long): Boolean

    /** Asks the bridge to load the database with [sha256] for F3 decoding. Returns false when it refuses. */
    suspend fun load(sha256: String): Boolean
}

/** How the database was found. */
enum class QdbOrigin {
    /** The profile lists the running build ID. */
    KNOWN_BUILD,

    /** The database was read from the phone and hashed, now or on an earlier start of this build. */
    EXTRACTED,
}

/** Why F3 decoding is off. */
enum class QdbMismatchReason(val key: String) {
    /** The modem gave no build ID. */
    NO_BUILD_ID("no_build_id"),

    /** The profile does not list the build and the database could not be read from the phone. */
    EXTRACTION_FAILED("extraction_failed"),

    /** A database was found, but no F3 map was written against it. */
    NO_MAP("no_map"),

    /** The bridge refused to load the selected database. */
    LOAD_REFUSED("load_refused"),

    /** The bridge reports another database than the selected one. */
    LOADED_DIFFERS("loaded_differs"),
}

/** The end of one qdb match. */
sealed interface QdbMatchResult {
    /** The modem build ID, or null when the modem gave none. */
    val buildId: String?

    /** What the result adds to the capability merge, per capability. */
    val declarations: Map<CapabilityId, Availability>

    /** The F3 map state for the generic fallback rules. */
    val f3MapState: F3MapState

    /**
     * A database and an F3 map fit the running build, and the bridge loads that database.
     *
     * @property qdbSha256 The selected database digest.
     * @property mapId The active F3 map.
     */
    data class Matched(override val buildId: String, val qdbSha256: String, val mapId: String, val origin: QdbOrigin) :
        QdbMatchResult {
        override val declarations: Map<CapabilityId, Availability> get() = emptyMap()
        override val f3MapState: F3MapState get() = F3MapState.ACTIVE
    }

    /**
     * F3 decoding is off. Every F3 capability is unavailable with reason qdb mismatch, and Health
     * shows [QdbMatcher.HEALTH_STRING_KEY] with the build ID.
     *
     * @property qdbSha256 The database digest that was found, or null.
     */
    data class Mismatch(override val buildId: String?, val reason: QdbMismatchReason, val qdbSha256: String? = null) :
        QdbMatchResult {
        override val declarations: Map<CapabilityId, Availability>
            get() = QdbMatcher.F3_CAPABILITIES.associateWith {
                Availability(
                    status = AvailabilityStatus.UNAVAILABLE,
                    reasonKey = CapabilityReasons.QDB_MISMATCH,
                    requiredLevel = null,
                    confidence = AvailabilityConfidence.PROBED,
                )
            }
        override val f3MapState: F3MapState get() = F3MapState.NONE
    }
}

/**
 * Picks the qdb and the F3 map that belong to the running modem build.
 *
 * 1. The profile lists the build ID in `qdb.qdbs` (exact match, the main database first): that
 *    database is selected. The active map must have a `build_prefix` that the build ID starts with
 *    and must list the database digest.
 * 2. Otherwise the database digest that this build gave on an earlier start is used, when the
 *    cached file is still there and intact.
 * 3. Otherwise the bridge reads the database from `qdb.source` and `qdb.path` (read-only), the app
 *    hashes it and caches it under its digest. A map is active only when it lists that digest.
 * 4. The bridge is told to load the selected database by digest.
 *
 * When no step finds a database and a map, F3 decoding is off: [QdbMatchResult.Mismatch]. A later
 * report of the bridge that it loaded another database turns a match into a mismatch too
 * ([verifyLoaded]): never a silent mismatch.
 *
 * Run [match] before the analyzers activate, at every app start, so an OS or modem update is seen.
 */
class QdbMatcher(
    private val bridge: QdbBridge,
    private val cache: QdbCache,
    private val maps: List<F3MapMatch>,
    private val maxQdbBytes: Long = DEFAULT_MAX_QDB_BYTES,
    private val extractTimeoutMs: Long = EXTRACT_TIMEOUT_MS,
    private val loadTimeoutMs: Long = LOAD_TIMEOUT_MS,
) {

    /** Matches [profile] against the running build [extBuildId]. Never throws, except for cancellation. */
    suspend fun match(profile: DeviceProfile, extBuildId: String?): QdbMatchResult {
        val build = cleanBuildId(extBuildId) ?: return QdbMatchResult.Mismatch(null, QdbMismatchReason.NO_BUILD_ID)

        val known = profile.qdb.qdbs
            .filter { it.buildId?.trim() == build }
            .sortedBy { if (it.role == QdbRole.MAIN || it.role == null) 0 else 1 }
            .firstOrNull()
        if (known != null) {
            val map = mapFor(known.sha256, build, requirePrefix = true)
                ?: return QdbMatchResult.Mismatch(build, QdbMismatchReason.NO_MAP, known.sha256)
            return loadAndReport(build, known.sha256, map, QdbOrigin.KNOWN_BUILD)
        }

        val cached = cache.digestForBuild(build)?.takeIf { cache.contains(it, maxQdbBytes) }
        val sha =
            cached ?: extract(profile) ?: return QdbMatchResult.Mismatch(build, QdbMismatchReason.EXTRACTION_FAILED)
        if (cached == null) cache.rememberBuild(build, sha)
        val map = mapFor(sha, build, requirePrefix = false)
            ?: return QdbMatchResult.Mismatch(build, QdbMismatchReason.NO_MAP, sha)
        return loadAndReport(build, sha, map, QdbOrigin.EXTRACTED)
    }

    /**
     * Checks the digest that the bridge reports as loaded against [result]. A match whose digest
     * differs, or a missing report, becomes a mismatch. A mismatch stays as it is.
     */
    fun verifyLoaded(result: QdbMatchResult, loadedSha256: String?): QdbMatchResult = when (result) {
        is QdbMatchResult.Mismatch -> result

        is QdbMatchResult.Matched ->
            if (loadedSha256?.trim()?.lowercase() == result.qdbSha256) {
                result
            } else {
                QdbMatchResult.Mismatch(
                    result.buildId,
                    QdbMismatchReason.LOADED_DIFFERS,
                    loadedSha256?.take(SHA256_CHARS),
                )
            }
    }

    private suspend fun loadAndReport(build: String, sha: String, map: F3MapMatch, origin: QdbOrigin): QdbMatchResult {
        val loaded = try {
            withTimeout(loadTimeoutMs) { bridge.load(sha) }
        } catch (e: TimeoutCancellationException) {
            false
        } catch (e: CancellationException) {
            throw e
        } catch (e: RuntimeException) {
            false
        } catch (e: IOException) {
            false
        }
        if (!loaded) return QdbMatchResult.Mismatch(build, QdbMismatchReason.LOAD_REFUSED, sha)
        return QdbMatchResult.Matched(build, sha, map.mapId, origin)
    }

    /** Reads the database from the phone into the cache. Returns its digest, or null. */
    private suspend fun extract(profile: DeviceProfile): String? {
        cache.cleanPartial()
        val partial = try {
            cache.newPartialFile()
        } catch (e: IOException) {
            return null
        }
        val ok = try {
            withTimeout(extractTimeoutMs) {
                bridge.extract(profile.qdb.source, profile.qdb.path, partial, maxQdbBytes)
            }
        } catch (e: TimeoutCancellationException) {
            false
        } catch (e: CancellationException) {
            partial.delete()
            throw e
        } catch (e: RuntimeException) {
            false
        } catch (e: IOException) {
            false
        }
        if (!ok) {
            partial.delete()
            return null
        }
        return cache.commit(partial, maxQdbBytes)
    }

    /**
     * The map for the database [sha]. With [requirePrefix] the build ID must also start with the
     * map's build prefix. Several maps: the highest version, then the longest prefix, then the
     * smallest id, so the result never depends on the input order.
     */
    private fun mapFor(sha: String, build: String, requirePrefix: Boolean): F3MapMatch? = maps
        .filter { sha in it.qdbSha256 && (!requirePrefix || build.startsWith(it.buildPrefix)) }
        .sortedWith(
            compareByDescending<F3MapMatch> { it.version }
                .thenByDescending { it.buildPrefix.length }
                .thenBy { it.mapId },
        )
        .firstOrNull()

    companion object {
        /** The Health string key for a mismatch. Its one argument is the modem build ID. */
        const val HEALTH_STRING_KEY: String = "qdb_health_mismatch"

        /** The capabilities that need the matched qdb and an active F3 map. */
        val F3_CAPABILITIES: List<CapabilityId> = listOf(CapabilityId("data.qdb.matched"), CapabilityId("data.f3_map"))

        /** The largest qdb file read from the phone. The reference database is far smaller. */
        const val DEFAULT_MAX_QDB_BYTES: Long = 128L * 1024 * 1024

        const val EXTRACT_TIMEOUT_MS: Long = 120_000L
        const val LOAD_TIMEOUT_MS: Long = 30_000L

        /** The longest build ID kept. A longer value is cut there. */
        const val MAX_BUILD_ID_CHARS: Int = 256

        private const val SHA256_CHARS = 64

        /** The build ID without spaces at the ends, cut to [MAX_BUILD_ID_CHARS], or null when empty. */
        fun cleanBuildId(raw: String?): String? =
            raw?.trim()?.take(MAX_BUILD_ID_CHARS)?.takeIf { it.isNotEmpty() && it.none { c -> c.isISOControl() } }

        /**
         * The probe diff entry for a change of the qdb match between two starts, or null when the
         * outcome is the same. Capabilities lost or gained follow from the two results' declarations.
         */
        fun diffEntry(previous: QdbMatchResult?, current: QdbMatchResult): DiffEntry? {
            val from = previous?.let { describe(it) }
            val to = describe(current)
            return if (from == to) null else DiffEntry(DiffKind.FACT, DIFF_ITEM, from, to)
        }

        /** The probe diff item name of the qdb match. */
        const val DIFF_ITEM: String = "qdb_match"

        private fun describe(result: QdbMatchResult): String = when (result) {
            is QdbMatchResult.Matched -> "matched ${result.mapId} ${result.qdbSha256.take(SHORT_SHA)}"
            is QdbMatchResult.Mismatch -> "mismatch ${result.reason.key}"
        }

        private const val SHORT_SHA = 12
    }
}
