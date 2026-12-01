package dev.nightjar.mast.dal.registry.probe.draft

import dev.nightjar.mast.dal.api.model.NvEntry
import dev.nightjar.mast.dal.api.provider.NvStore
import dev.nightjar.mast.dal.registry.chipset.EfsData
import dev.nightjar.mast.dal.registry.probe.checks.Evidence
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.coroutines.cancellation.CancellationException
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/**
 * Lists one modem file system folder. It has no write function, so code that holds only an
 * [EfsLister] cannot change the modem file system.
 */
fun interface EfsLister {
    /** Returns the entries of [dir]. Throws or returns an empty list when the folder cannot be read. */
    suspend fun list(dir: String): List<NvEntry>

    companion object {
        /** An [EfsLister] that uses only [NvStore.list] of [store]. */
        fun of(store: NvStore): EfsLister = EfsLister { dir -> store.list(dir) }
    }
}

/** One entry of the modem file tree: its path and whether it is a folder. Names only, no content. */
data class EfsTreeEntry(val path: String, val isDirectory: Boolean)

/**
 * The result of a tree walk.
 *
 * @property entries The entries found, in walk order (each folder before its contents, names sorted).
 * @property rootListed True when the root folder answered.
 * @property truncated Entries left out because the walk reached [EfsTreeWalker.maxEntries].
 * @property badNames Entries left out because the name is not a plain file name.
 * @property failedDirs Folders that did not answer, timed out or failed.
 * @property skippedDirs Folders not opened because they are on the do-not-open list.
 * @property timedOut True when the whole walk reached its time limit.
 * @property root The root folder of the walk, or null when no walk ran (the chipset family has no modem file tree).
 * @property maxDepth The depth limit of the walk, or 0 when no walk ran.
 */
data class EfsTree(
    val entries: List<EfsTreeEntry>,
    val rootListed: Boolean,
    val truncated: Int,
    val badNames: Int,
    val failedDirs: Int,
    val skippedDirs: Int,
    val timedOut: Boolean,
    val root: String? = null,
    val maxDepth: Int = 0,
) {
    companion object {
        /** The result when no walk ran. */
        val NOT_WALKED: EfsTree = EfsTree(
            entries = emptyList(),
            rootListed = false,
            truncated = 0,
            badNames = 0,
            failedDirs = 0,
            skippedDirs = 0,
            timedOut = false,
        )
    }
}

/**
 * Walks the modem file tree under [root] to at most [maxDepth] levels, read-only and names only.
 *
 * - It calls only [EfsLister.list]. It never reads file content and never writes.
 * - Each folder call has [dirTimeout], and the whole walk has [totalTimeout].
 * - A name must be a plain file name (letters, digits, `_`, `-`, `.`, not `.` or `..`, at most
 *   [MAX_NAME_CHARS]). The child path is built from the parent path and the name, never taken from
 *   the answer, so an answer cannot point the walk outside [root].
 * - A name with a long digit run (it could hold an identifier) is left out and counted.
 * - Folders on [doNotOpen] are listed by name but never opened.
 * - At most [maxEntries] entries are kept. Every drop is counted.
 */
class EfsTreeWalker(
    private val lister: EfsLister,
    val root: String,
    val maxDepth: Int = DEFAULT_MAX_DEPTH,
    val maxEntries: Int = DEFAULT_MAX_ENTRIES,
    private val dirTimeout: Duration = 2.seconds,
    private val totalTimeout: Duration = 20.seconds,
    private val doNotOpen: Set<String>,
) {
    init {
        require(root.startsWith("/") && !root.endsWith("/") && root.split('/').drop(1).all(::isPlainName)) {
            "root must be a canonical absolute path: $root"
        }
        require(maxDepth in 1..MAX_DEPTH_LIMIT) { "maxDepth must be 1 to $MAX_DEPTH_LIMIT: $maxDepth" }
        require(maxEntries in 1..MAX_ENTRIES_LIMIT) { "maxEntries must be 1 to $MAX_ENTRIES_LIMIT: $maxEntries" }
        require(dirTimeout.isPositive() && dirTimeout.isFinite()) { "dirTimeout must be positive: $dirTimeout" }
        require(totalTimeout.isPositive() && totalTimeout.isFinite()) { "totalTimeout must be positive: $totalTimeout" }
    }

    private class State {
        val entries = ArrayList<EfsTreeEntry>()
        var rootListed = false
        var truncated = 0
        var badNames = 0
        var failedDirs = 0
        var skippedDirs = 0
    }

    /** Walks the tree. Never throws except for cancellation of the caller. */
    suspend fun walk(): EfsTree {
        val state = State()
        val finished = withTimeoutOrNull(totalTimeout) {
            walkDir(root, depth = 1, state)
            true
        }
        return EfsTree(
            entries = state.entries.toList(),
            rootListed = state.rootListed,
            truncated = state.truncated,
            badNames = state.badNames,
            failedDirs = state.failedDirs,
            skippedDirs = state.skippedDirs,
            timedOut = finished == null,
            root = root,
            maxDepth = maxDepth,
        )
    }

    private suspend fun walkDir(dir: String, depth: Int, state: State) {
        val listed = listOnce(dir)
        if (listed == null) {
            state.failedDirs++
            return
        }
        if (dir == root) state.rootListed = true
        val children = listed
            .mapNotNull { entry ->
                if (isPlainName(entry.name) && Evidence.maskDigitRuns(entry.name) == entry.name) {
                    entry
                } else {
                    state.badNames++
                    null
                }
            }
            .distinctBy { it.name }
            .sortedBy { it.name }
        for (child in children) {
            val path = "$dir/${child.name}"
            if (state.entries.size >= maxEntries) {
                state.truncated++
                continue
            }
            state.entries.add(EfsTreeEntry(path, child.isDirectory))
            if (!child.isDirectory || depth >= maxDepth) continue
            if (path in doNotOpen) {
                state.skippedDirs++
                continue
            }
            walkDir(path, depth + 1, state)
        }
    }

    /** Lists [dir] within [dirTimeout]. Returns null when it fails or times out. */
    private suspend fun listOnce(dir: String): List<NvEntry>? = try {
        withTimeoutOrNull(dirTimeout) { lister.list(dir) }
    } catch (e: TimeoutCancellationException) {
        // A timeout inside the lister. A timeout of the caller cancels it, and ensureActive throws.
        currentCoroutineContext().ensureActive()
        null
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        null
    }

    companion object {
        /** A walker for the modem file tree that a chipset family names in the chipset data. */
        fun forFamily(lister: EfsLister, efs: EfsData): EfsTreeWalker =
            EfsTreeWalker(lister, efs.defaultRoot, doNotOpen = efs.doNotOpen)

        const val DEFAULT_MAX_DEPTH: Int = 4
        const val DEFAULT_MAX_ENTRIES: Int = 2_048
        const val MAX_DEPTH_LIMIT: Int = 4
        const val MAX_ENTRIES_LIMIT: Int = 16_384
        const val MAX_NAME_CHARS: Int = 64

        /** True when [name] is a plain file name. */
        fun isPlainName(name: String): Boolean = name.length in 1..MAX_NAME_CHARS &&
            name != "." && name != ".." &&
            name.all { it in 'a'..'z' || it in 'A'..'Z' || it in '0'..'9' || it == '_' || it == '-' || it == '.' }
    }
}
