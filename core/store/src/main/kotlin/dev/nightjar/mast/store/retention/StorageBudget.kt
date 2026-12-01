package dev.nightjar.mast.store.retention

import java.io.File
import java.nio.file.Files

/** The size of all app data on the device. */
interface StorageBudget {
    /** Bytes in use, or null when the size cannot be measured. Null never starts a trim. */
    suspend fun usedBytes(): Long?
}

/**
 * The total cap on app data.
 *
 * A trim starts when the data in use reaches [startPermille] per mille of [capBytes]. It deletes
 * until the estimate is at [targetPermille] per mille, so the next run does not trim again at once.
 */
data class TotalCap(
    val capBytes: Long = DEFAULT_CAP_BYTES,
    val startPermille: Int = 950,
    val targetPermille: Int = 900,
) {
    init {
        require(capBytes in 1..MAX_CAP_BYTES) { "Cap must be from 1 byte to $MAX_CAP_BYTES bytes: $capBytes" }
        require(targetPermille in 1..startPermille) { "Target must be positive and not above the start" }
        require(startPermille <= PER_MILLE) { "Start must not be above the cap" }
    }

    /** The size at which a trim starts. [MAX_CAP_BYTES] keeps the product in range. */
    val startBytes: Long get() = capBytes * startPermille / PER_MILLE

    /** The size a trim deletes down to. */
    val targetBytes: Long get() = capBytes * targetPermille / PER_MILLE

    companion object {
        /** 5 GB. */
        const val DEFAULT_CAP_BYTES: Long = 5_000_000_000L

        private const val PER_MILLE = 1000

        /** A cap above this value could overflow the per-mille arithmetic. */
        const val MAX_CAP_BYTES: Long = Long.MAX_VALUE / PER_MILLE
    }
}

/**
 * Adds the sizes of the files under [roots]. Symbolic links are not followed. When the walk finds
 * more than [maxFiles] entries, or a folder cannot be listed, the size is unknown (null).
 */
class DirectoryStorageBudget(
    private val roots: List<File>,
    private val maxFiles: Int = DEFAULT_MAX_FILES,
) : StorageBudget {

    init {
        require(maxFiles > 0) { "The file limit must be positive" }
    }

    override suspend fun usedBytes(): Long? {
        var total = 0L
        var seen = 0
        val pending = ArrayDeque<File>()
        for (root in roots) if (root.exists()) pending.addLast(root)
        while (pending.isNotEmpty()) {
            val file = pending.removeFirst()
            if (++seen > maxFiles) return null
            if (Files.isSymbolicLink(file.toPath())) continue
            if (file.isDirectory) {
                val children = file.listFiles() ?: return null
                for (child in children) pending.addLast(child)
            } else {
                total = if (Long.MAX_VALUE - total < file.length()) Long.MAX_VALUE else total + file.length()
            }
        }
        return total
    }

    companion object {
        const val DEFAULT_MAX_FILES: Int = 200_000
    }
}
