package dev.nightjar.mast.downloader.regions

import dev.nightjar.mast.downloader.model.PlaceholderKind
import dev.nightjar.mast.downloader.model.RegionFileJob
import java.io.File
import java.io.IOException
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.StandardCopyOption

/**
 * The folder of the map region files, inside the app's private storage that Android does not back up:
 * `<root>/<region id>/<build>.pmtiles`, the partial file `<build>.pmtiles.part`, and the cached
 * manifest with its signature and entity tag in `<root>`.
 *
 * Every path is built from a checked region id (a slug) and a checked build (1 to 9 digits), never from
 * a stored file name, so a bad row can never point outside [root].
 */
public class RegionFiles(
    private val root: File,
    private val usableSpace: (File) -> Long = { it.usableSpace },
) {
    /** The cached manifest. It was verified before it was stored. */
    public val manifestFile: File get() = File(root, "manifest.json")

    /** The signature of the cached manifest. */
    public val signatureFile: File get() = File(root, "manifest.json.sig")

    /** The entity tag of the cached manifest, for a conditional request. */
    public val manifestEtagFile: File get() = File(root, "manifest.etag")

    /** The final file of a region at a build, or null when the id or the build is not valid. */
    public fun file(regionId: String, build: String): File? =
        regionDir(regionId, build)?.let { File(it, "$build.pmtiles") }

    /** The partial file of a region at a build, or null when the id or the build is not valid. */
    public fun partFile(regionId: String, build: String): File? =
        regionDir(regionId, build)?.let { File(it, "$build.pmtiles.part") }

    /** The bytes that the phone can still store in the folder. A value that cannot be read gives [Long.MAX_VALUE]. */
    public fun freeBytes(): Long = try {
        root.mkdirs()
        usableSpace(root).let { if (it <= 0L) 0L else it }
    } catch (e: SecurityException) {
        Long.MAX_VALUE
    }

    /** Makes the folder of the region and returns the file, or null when the id or the build is not valid. */
    public fun prepare(regionId: String, build: String): File? {
        val dir = regionDir(regionId, build) ?: return null
        if (!dir.isDirectory && !dir.mkdirs() && !dir.isDirectory) return null
        return dir
    }

    /**
     * Moves the complete [part] file to its final name in one step. The final file never holds
     * partial content: it appears whole or not at all.
     */
    @Throws(IOException::class)
    public fun commit(part: File, final: File) {
        try {
            Files.move(part.toPath(), final.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
        } catch (e: AtomicMoveNotSupportedException) {
            throw IOException("The storage cannot move a file in one step", e)
        }
    }

    /** Deletes the final file and the partial file of one build. True when nothing is left. */
    public fun delete(regionId: String, build: String): Boolean {
        val final = file(regionId, build) ?: return true
        val part = partFile(regionId, build) ?: return true
        val a = !final.exists() || final.delete()
        val b = !part.exists() || part.delete()
        // An empty folder of the region goes too.
        final.parentFile?.let { dir -> if (dir.isDirectory && dir.list().isNullOrEmpty()) dir.delete() }
        return a && b
    }

    /** The sizes in bytes of the files that are on disk for [regionId] and [build]: final file, then partial file. */
    public fun sizes(regionId: String, build: String): Pair<Long, Long> {
        val final = file(regionId, build)?.takeIf { it.isFile }?.length() ?: 0L
        val part = partFile(regionId, build)?.takeIf { it.isFile }?.length() ?: 0L
        return final to part
    }

    /** One file in the folder: the region id, the build, the file and whether it is a partial file. */
    public class Entry(public val regionId: String, public val build: String, public val file: File, public val partial: Boolean)

    /**
     * Every region file and partial file in the folder whose name is valid. Other names are not listed,
     * so a stray file is never deleted by this class.
     */
    public fun entries(): List<Entry> {
        val result = ArrayList<Entry>()
        val dirs = root.listFiles { f -> f.isDirectory && PlaceholderKind.Slug.accepts(f.name) } ?: return result
        for (dir in dirs) {
            val children = dir.listFiles { f -> f.isFile } ?: continue
            for (child in children) {
                val match = FILE_NAME.matchEntire(child.name) ?: continue
                result += Entry(dir.name, match.groupValues[1], child, partial = match.groupValues[2].isNotEmpty())
            }
        }
        return result
    }

    private fun regionDir(regionId: String, build: String): File? {
        if (!PlaceholderKind.Slug.accepts(regionId)) return null
        if (RegionFileJob.of(regionId, build) == null) return null
        return File(root, regionId)
    }

    private companion object {
        val FILE_NAME = Regex("""([0-9]{1,9})\.pmtiles(\.part)?""")
    }
}
