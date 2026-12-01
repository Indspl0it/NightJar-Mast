package dev.nightjar.mast.enforcement.actions.nv_knob_explorer

import dev.nightjar.mast.dal.api.model.NvEntry
import dev.nightjar.mast.dal.api.model.NvReadResult
import dev.nightjar.mast.dal.api.provider.NvStore
import dev.nightjar.mast.enforcement.backup.ModemBuildSource
import dev.nightjar.mast.enforcement.runtime.AndroidEnforcementLog
import dev.nightjar.mast.enforcement.runtime.EnforcementLog
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeout
import java.util.Optional
import javax.inject.Inject
import javax.inject.Singleton

/**
 * The modem settings explorer for research mode. It only reads: it lists modem file system
 * directories, reads files, looks them up in the knob catalogue and compares them with the
 * carrier default. Its only modem access is [ReadOnlyNvSource], which has no change operation.
 *
 * - Every bridge call has a timeout, and every list is bounded.
 * - [open] matches the catalogue against the current modem build. After an update of the modem
 *   firmware the next [open] matches it again.
 */
@Singleton
class NvKnobExplorer internal constructor(
    private val source: ReadOnlyNvSource?,
    private val catalogSource: KnobCatalogSource?,
    private val defaults: CarrierDefaults?,
    private val builds: ModemBuildSource?,
    private val log: EnforcementLog,
    private val config: ExplorerConfig = ExplorerConfig.DEFAULT,
) {
    @Inject
    constructor(
        store: Optional<NvStore>,
        catalogSource: Optional<KnobCatalogSource>,
        defaults: Optional<CarrierDefaults>,
        builds: Optional<ModemBuildSource>,
        log: AndroidEnforcementLog,
    ) : this(
        source = store.orElse(null)?.readOnly(),
        catalogSource = catalogSource.orElse(null),
        defaults = defaults.orElse(null),
        builds = builds.orElse(null),
        log = log,
    )

    private val lock = Mutex()
    private var catalog: KnobCatalog? = null
    private var catalogRead = false
    private val sessionFlow = MutableStateFlow<ExplorerSession?>(null)

    /** The last [open] result: the modem build and the catalogue match for it. */
    val session: StateFlow<ExplorerSession?> = sessionFlow.asStateFlow()

    /**
     * Opens the explorer: loads the catalogue once and matches it against the current modem build.
     * When the build changed since the last open (an update), the match is made again.
     */
    suspend fun open(): ExplorerSession = lock.withLock {
        val loaded = loadCatalog()
        val build = currentBuild()
        val previous = sessionFlow.value
        if (previous != null && previous.build == build && previous.catalogueLoaded == (loaded != null)) {
            return@withLock previous
        }
        val knobs = (loaded ?: KnobCatalog.EMPTY).knobs.values.map { KnobStatus(it, matchOf(it, build)) }
        val session = ExplorerSession(
            build = build,
            knobs = knobs,
            catalogueLoaded = loaded != null,
            catalogueProblems = loaded?.problems?.size ?: 0,
            buildChanged = previous != null && previous.build != build,
        )
        sessionFlow.value = session
        session
    }

    /**
     * Lists [dir] and gives the entries from [offset], at most [limit] of them, sorted by name, each
     * with its type and size.
     */
    suspend fun list(dir: String, offset: Int = 0, limit: Int = config.pageSize): ListingResult {
        val store = source ?: return ListingResult.Unavailable
        val raw = try {
            withTimeout(config.listTimeoutMs) { store.list(dir) }
        } catch (e: CancellationException) {
            if (e is TimeoutCancellationException) return ListingResult.Failed(TIMEOUT)
            throw e
        } catch (e: Exception) {
            log.warn("explorer: the listing failed.", e)
            return ListingResult.Failed(codeOf(e))
        }
        val valid = raw.asSequence().take(config.maxEntries + 1).filter { isChildOf(it, dir) }
            .distinctBy { it.name }.sortedBy { it.name }.toList()
        val truncated = valid.size > config.maxEntries || raw.size > config.maxEntries
        val entries = if (valid.size > config.maxEntries) valid.subList(0, config.maxEntries) else valid
        val dropped = (raw.size.coerceAtMost(config.maxEntries + 1) - valid.size).coerceAtLeast(0)
        val from = offset.coerceIn(0, entries.size)
        val pageEnd = (from + limit.coerceIn(1, config.pageSize)).coerceAtMost(entries.size)
        val knobs = lock.withLock { loadCatalog() }?.knobs.orEmpty()
        val page = mutableListOf<ExplorerEntry>()
        for (entry in entries.subList(from, pageEnd)) {
            page += describe(store, entry, knobs)
        }
        return ListingResult.Listed(
            dir = dir,
            total = entries.size,
            offset = from,
            entries = page,
            dropped = dropped,
            truncated = truncated,
        )
    }

    /**
     * Shows one file: its current bytes, the carrier default, the "differs" flag and the catalogue
     * entry with its match for the current modem build.
     */
    suspend fun inspect(path: String): InspectResult {
        val store = source ?: return InspectResult.Unavailable
        val current = readCurrent(store, path)
        val carrier = carrierDefault(path)
        val session = open()
        val knob = catalog?.knobs?.get(path)
        return InspectResult.Shown(
            KnobView(
                path = path,
                current = current,
                carrierDefault = carrier,
                differs = differs(current, carrier),
                knob = knob,
                match = knob?.let { matchOf(it, session.build) } ?: CatalogueMatch.NOT_IN_CATALOGUE,
                build = session.build,
            ),
        )
    }

    private suspend fun describe(
        store: ReadOnlyNvSource,
        entry: NvEntry,
        knobs: Map<String, Knob>,
    ): ExplorerEntry {
        if (entry.isDirectory) {
            return ExplorerEntry(entry.name, entry.path, EntryType.DIRECTORY, null, entry.path in knobs)
        }
        val stat = try {
            withTimeout(config.statTimeoutMs) { store.stat(entry.path) }
        } catch (e: CancellationException) {
            if (e !is TimeoutCancellationException) throw e
            null
        } catch (e: Exception) {
            null
        }
        val type = when {
            stat == null -> EntryType.UNKNOWN
            stat.isDirectory -> EntryType.DIRECTORY
            else -> EntryType.FILE
        }
        val size = stat?.takeUnless { it.isDirectory }?.sizeBytes?.takeIf { it >= 0 }
        return ExplorerEntry(entry.name, entry.path, type, size, entry.path in knobs)
    }

    private suspend fun readCurrent(store: ReadOnlyNvSource, path: String): NvValue = try {
        when (val result = withTimeout(config.readTimeoutMs) { store.read(path) }) {
            is NvReadResult.Present -> NvValue.Present(result.bytes.copyOf(), config.maxShownBytes)
            NvReadResult.Absent -> NvValue.Absent
            is NvReadResult.Error -> NvValue.Unknown(READ_ERROR)
        }
    } catch (e: CancellationException) {
        if (e !is TimeoutCancellationException) throw e
        NvValue.Unknown(TIMEOUT)
    } catch (e: Exception) {
        log.warn("explorer: the read failed.", e)
        NvValue.Unknown(codeOf(e))
    }

    private suspend fun carrierDefault(path: String): CarrierDefault {
        val source = defaults ?: return CarrierDefault.Unknown(NO_SOURCE)
        return try {
            withTimeout(config.readTimeoutMs) { source.defaultOf(path) }
        } catch (e: CancellationException) {
            if (e !is TimeoutCancellationException) throw e
            CarrierDefault.Unknown(TIMEOUT)
        } catch (e: Exception) {
            CarrierDefault.Unknown(codeOf(e))
        }
    }

    private suspend fun loadCatalog(): KnobCatalog? {
        if (catalogRead) return catalog
        val text = try {
            catalogSource?.read()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            null
        }
        if (text == null) {
            // A missing source can appear later (for example after an app update), so read again next time.
            return null
        }
        val decoded = KnobCatalogDecoder.decode(text)
        if (decoded == null) {
            log.warn("explorer: the knob catalogue is not valid.")
        } else if (decoded.problems.isNotEmpty()) {
            log.warn("explorer: ${decoded.problems.size} catalogue entries were dropped.")
        }
        catalog = decoded
        catalogRead = true
        return decoded
    }

    private suspend fun currentBuild(): String? = try {
        builds?.currentBuild()?.trim()?.takeIf { it.isNotEmpty() && it.length <= MAX_BUILD }
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        null
    }

    /** The entry must be a direct child of [dir], with a plain name, as the bridge data is not trusted. */
    private fun isChildOf(entry: NvEntry, dir: String): Boolean {
        val name = entry.name
        if (name.isEmpty() || name.length > MAX_NAME || name == "." || name == ".." || '/' in name) return false
        if ('\u0000' in name) return false
        val expected = if (dir == ROOT) "/$name" else "$dir/$name"
        return entry.path == expected
    }

    companion object {
        /** The bridge call timed out. */
        const val TIMEOUT: String = "timeout"

        /** The backend reported a read error. */
        const val READ_ERROR: String = "read_error"

        /** No carrier default source is bound. */
        const val NO_SOURCE: String = "no_source"

        private const val ROOT: String = "/"
        private const val MAX_NAME: Int = 255
        private const val MAX_BUILD: Int = 128

        /** The match of [knob] for [build]: not checked when the build is unknown or not listed. */
        fun matchOf(knob: Knob, build: String?): CatalogueMatch = if (build != null && build in knob.seenInFirmware) {
            CatalogueMatch.MATCHED
        } else {
            CatalogueMatch.NOT_CHECKED_FOR_BUILD
        }

        /** True or false only when both values are known. */
        fun differs(current: NvValue, carrier: CarrierDefault): Boolean? = when {
            current is NvValue.Present && carrier is CarrierDefault.Value ->
                !current.bytes.contentEquals(carrier.bytes)
            current is NvValue.Absent && carrier is CarrierDefault.Value -> true
            current is NvValue.Absent && carrier is CarrierDefault.NotSet -> false
            else -> null
        }

        private fun codeOf(e: Exception): String = e.javaClass.simpleName.ifEmpty { "error" }.take(MAX_NAME)
    }
}

/**
 * The limits of the explorer.
 *
 * @property pageSize the most entries in one page.
 * @property maxEntries the most entries kept from one directory.
 * @property maxShownBytes the most bytes shown as hexadecimal text.
 */
data class ExplorerConfig(
    val pageSize: Int,
    val maxEntries: Int,
    val maxShownBytes: Int,
    val listTimeoutMs: Long,
    val statTimeoutMs: Long,
    val readTimeoutMs: Long,
) {
    init {
        require(pageSize in 1..MAX_PAGE) { "The page size is out of range." }
        require(maxEntries in 1..MAX_ENTRIES) { "The entry limit is out of range." }
        require(maxShownBytes in 1..MAX_SHOWN) { "The shown byte limit is out of range." }
        require(listOf(listTimeoutMs, statTimeoutMs, readTimeoutMs).all { it in 1..MAX_TIMEOUT_MS }) {
            "A timeout is out of range."
        }
    }

    companion object {
        private const val MAX_PAGE: Int = 500
        private const val MAX_ENTRIES: Int = 20_000
        private const val MAX_SHOWN: Int = 65_536
        private const val MAX_TIMEOUT_MS: Long = 60_000L

        /** 100 entries a page, 10 000 a directory, 4 KiB shown. */
        val DEFAULT: ExplorerConfig = ExplorerConfig(
            pageSize = 100,
            maxEntries = 10_000,
            maxShownBytes = 4_096,
            listTimeoutMs = 10_000L,
            statTimeoutMs = 3_000L,
            readTimeoutMs = 5_000L,
        )
    }
}

/** The type of one directory entry. */
enum class EntryType { DIRECTORY, FILE, UNKNOWN }

/**
 * One directory entry.
 *
 * @property sizeBytes the file size, or null for a directory or when unknown.
 * @property known true when the catalogue has the path.
 */
data class ExplorerEntry(
    val name: String,
    val path: String,
    val type: EntryType,
    val sizeBytes: Long?,
    val known: Boolean,
)

/** The result of [NvKnobExplorer.list]. */
sealed interface ListingResult {
    /**
     * One page of a directory.
     *
     * @property total the entries of the directory after the checks.
     * @property dropped the entries that the bridge gave with a bad name or path.
     * @property truncated true when the directory has more entries than the limit.
     * @property resultCode the bridge result of the listing.
     */
    data class Listed(
        val dir: String,
        val total: Int,
        val offset: Int,
        val entries: List<ExplorerEntry>,
        val dropped: Int,
        val truncated: Boolean,
        val resultCode: String = OK,
    ) : ListingResult

    /** The listing failed. [resultCode] is a short key. */
    data class Failed(val resultCode: String) : ListingResult

    /** No modem file access is bound. */
    data object Unavailable : ListingResult

    companion object {
        /** The result code of a listing that completed. */
        const val OK: String = "ok"
    }
}

/** The current value of one file. */
sealed interface NvValue {
    /** The file exists with [bytes]; [shownHex] is at most the shown limit, [truncated] when cut. */
    class Present(val bytes: ByteArray, maxShown: Int) : NvValue {
        val sizeBytes: Int get() = bytes.size
        val truncated: Boolean = bytes.size > maxShown
        val shownHex: String = hexOf(bytes, maxShown)

        override fun equals(other: Any?): Boolean =
            this === other || (other is Present && bytes.contentEquals(other.bytes))

        override fun hashCode(): Int = bytes.contentHashCode()

        override fun toString(): String = "Present(${bytes.size} bytes)"
    }

    /** The file does not exist. */
    data object Absent : NvValue

    /** The value cannot be read. [resultCode] is a short key. */
    data class Unknown(val resultCode: String) : NvValue
}

/** The first [max] bytes of [bytes] as lower-case hexadecimal text. */
private fun hexOf(bytes: ByteArray, max: Int): String {
    val count = bytes.size.coerceAtMost(max)
    val out = StringBuilder(count * 2)
    for (i in 0 until count) {
        val b = bytes[i].toInt() and BYTE_MASK
        out.append(HEX_DIGITS[b ushr NIBBLE]).append(HEX_DIGITS[b and NIBBLE_MASK])
    }
    return out.toString()
}

private const val HEX_DIGITS: String = "0123456789abcdef"
private const val BYTE_MASK: Int = 0xff
private const val NIBBLE: Int = 4
private const val NIBBLE_MASK: Int = 0x0f

/** How a catalogue entry relates to the current modem build. */
enum class CatalogueMatch {
    /** The catalogue saw the path in this build. */
    MATCHED,

    /** The catalogue has the path, but not for this build (or the build is unknown). */
    NOT_CHECKED_FOR_BUILD,

    /** The catalogue does not have the path. */
    NOT_IN_CATALOGUE,
}

/** One catalogue entry with its match for the current build. */
data class KnobStatus(val knob: Knob, val match: CatalogueMatch)

/**
 * The state of the explorer after [NvKnobExplorer.open].
 *
 * @property build the modem build, or null when unknown.
 * @property buildChanged true when the build differs from the build of the last open.
 */
data class ExplorerSession(
    val build: String?,
    val knobs: List<KnobStatus>,
    val catalogueLoaded: Boolean,
    val catalogueProblems: Int,
    val buildChanged: Boolean,
)

/**
 * One file as the explorer shows it.
 *
 * @property differs true when the current value differs from the carrier default, null when one of
 *   them is unknown.
 */
data class KnobView(
    val path: String,
    val current: NvValue,
    val carrierDefault: CarrierDefault,
    val differs: Boolean?,
    val knob: Knob?,
    val match: CatalogueMatch,
    val build: String?,
)

/** The result of [NvKnobExplorer.inspect]. */
sealed interface InspectResult {
    /** The file view. */
    data class Shown(val view: KnobView) : InspectResult

    /** No modem file access is bound. */
    data object Unavailable : InspectResult
}
