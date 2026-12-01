package dev.nightjar.mast.detection.runtime.compile

import android.content.res.AssetManager
import java.io.File
import java.io.FilterInputStream
import java.io.IOException
import java.io.InputStream
import java.net.URI
import java.net.URISyntaxException
import java.net.URL
import java.util.jar.JarFile
import kotlin.coroutines.cancellation.CancellationException

/**
 * One entry directly inside an analyzer folder.
 *
 * @property name A name that is unique in its source, for example `analyzers/null-cipher.yaml`.
 *   The loader uses it in every message, so a rejected file is easy to find.
 * @property fileName The last part of the path, for example `null-cipher.yaml`. The loader matches
 *   the glob against it.
 */
class AnalyzerAsset(
    val name: String,
    val fileName: String,
    private val opener: () -> InputStream,
) {
    /** Opens the entry for reading. The caller closes the stream. */
    @Throws(IOException::class)
    fun open(): InputStream = opener()

    override fun toString(): String = name
}

/**
 * An analyzer folder that could not be listed, while other folders of the same source could.
 *
 * @property name Where the folder is, for example a class-path root.
 * @property message Why it could not be listed.
 */
data class UnreadableRoot(val name: String, val message: String)

/**
 * What a source found.
 *
 * @property assets Every entry directly inside the analyzer folders that could be listed.
 * @property unreadableRoots The analyzer folders that could not be listed. The loader reports
 *   each one and still loads the entries of the other folders.
 */
data class AnalyzerListing(
    val assets: List<AnalyzerAsset>,
    val unreadableRoots: List<UnreadableRoot> = emptyList(),
)

/**
 * Where the loader finds analyzer descriptors. A source lists the entries directly inside the
 * analyzer folder of every module it can see. It does not filter them. The loader applies the
 * glob (`*.yaml`) itself, so the folder `analyzer-config` is never read as analyzers.
 */
fun interface AnalyzerAssetSource {
    /**
     * Returns every entry directly inside the analyzer folders, and the folders that could not be
     * listed.
     *
     * @throws IOException when the source cannot be listed at all.
     */
    @Throws(IOException::class)
    fun list(): AnalyzerListing

    companion object {
        /** The asset folder that holds analyzer descriptors. */
        const val ANALYZER_DIR: String = "analyzers"

        /** The asset folder that holds analyzer config files. The loader never reads it. */
        const val CONFIG_DIR: String = "analyzer-config"
    }
}

/**
 * Lists `assets/analyzers/` of the installed app. The Android build merges the assets of every
 * module into the app, so this one folder holds the descriptors of all modules.
 */
class AssetManagerAnalyzerSource(private val assets: AssetManager) : AnalyzerAssetSource {
    override fun list(): AnalyzerListing {
        val names = assets.list(AnalyzerAssetSource.ANALYZER_DIR) ?: return AnalyzerListing(emptyList())
        return AnalyzerListing(
            names.map { fileName ->
                val path = "${AnalyzerAssetSource.ANALYZER_DIR}/$fileName"
                AnalyzerAsset(path, fileName) { assets.open(path, AssetManager.ACCESS_STREAMING) }
            },
        )
    }
}

/**
 * Lists `assets/analyzers/` in every directory and jar on a JVM class path, for example in replay
 * and unit tests. Each class-path root that has the folder adds its entries. Two modules can have
 * a file with the same name, because [AnalyzerAsset.name] includes the root. A root that cannot
 * be listed (a folder that cannot be read, a broken jar, a protocol that cannot be listed) is
 * reported in [AnalyzerListing.unreadableRoots], and the other roots still load.
 *
 * @param classLoader The class loader whose roots are searched.
 */
class ClassPathAnalyzerSource(private val classLoader: ClassLoader) : AnalyzerAssetSource {
    override fun list(): AnalyzerListing {
        val out = mutableListOf<AnalyzerAsset>()
        val unreadable = mutableListOf<UnreadableRoot>()
        val roots = classLoader.getResources(RESOURCE_DIR)
        while (roots.hasMoreElements()) {
            val root = roots.nextElement()
            // Entries of a root are added only when the whole root was listed.
            val found = mutableListOf<AnalyzerAsset>()
            try {
                when (root.protocol) {
                    "file" -> listDirectory(root, found)
                    "jar" -> listJar(root, found)
                    else -> throw IOException("The protocol \"${root.protocol}\" cannot be listed.")
                }
                out += found
            } catch (e: CancellationException) {
                throw e
            } catch (e: IOException) {
                unreadable += UnreadableRoot(root.toString(), e.message ?: e.javaClass.simpleName)
            } catch (e: RuntimeException) {
                unreadable += UnreadableRoot(root.toString(), e.message ?: e.javaClass.simpleName)
            }
        }
        return AnalyzerListing(out, unreadable)
    }

    private fun listDirectory(root: URL, out: MutableList<AnalyzerAsset>) {
        val dir = try {
            File(root.toURI())
        } catch (e: URISyntaxException) {
            throw IOException("The class-path folder $root has no valid path.", e)
        } catch (e: IllegalArgumentException) {
            throw IOException("The class-path folder $root has no valid path.", e)
        }
        val files = dir.listFiles() ?: throw IOException("The folder $dir cannot be listed.")
        files.sortedBy { it.name }.forEach { file ->
            out += AnalyzerAsset("${dir.path}${File.separator}${file.name}", file.name) { file.inputStream() }
        }
    }

    private fun listJar(root: URL, out: MutableList<AnalyzerAsset>) {
        // A jar root is read as a local file with JarFile, not through a URL connection.
        val file = localJarOf(root)
        val jarUrl = file.toURI().toURL()
        JarFile(file).use { jar ->
            val prefix = "$RESOURCE_DIR/"
            val entries = jar.entries()
            while (entries.hasMoreElements()) {
                val entry = entries.nextElement()
                val rest = entry.name.removePrefix(prefix)
                // Only entries directly inside the folder. Subfolders are not part of the glob.
                if (!entry.name.startsWith(prefix) || rest.isEmpty() || rest.contains('/')) continue
                val entryName = entry.name
                out += AnalyzerAsset("$jarUrl!/$entryName", rest) { openEntry(file, entryName) }
            }
        }
    }

    /** The local jar file of a `jar:file:...!/...` root. */
    private fun localJarOf(root: URL): File {
        val inner = root.toString().removePrefix("jar:").substringBefore("!/")
        val uri = try {
            URI(inner)
        } catch (e: URISyntaxException) {
            throw IOException("The class-path entry $root has no valid jar path.", e)
        }
        if (uri.scheme != "file") throw IOException("The class-path entry $root is not a local jar.")
        return try {
            File(uri)
        } catch (e: IllegalArgumentException) {
            throw IOException("The class-path entry $root has no valid jar path.", e)
        }
    }

    /** A stream of one jar entry. Closing the stream closes the jar, so the file is never kept open. */
    private fun openEntry(file: File, entryName: String): InputStream {
        val jar = JarFile(file)
        try {
            val entry = jar.getJarEntry(entryName) ?: throw IOException("The jar entry $entryName is gone.")
            return object : FilterInputStream(jar.getInputStream(entry)) {
                override fun close() {
                    try {
                        super.close()
                    } finally {
                        jar.close()
                    }
                }
            }
        } catch (e: IOException) {
            jar.close()
            throw e
        }
    }

    private companion object {
        const val RESOURCE_DIR = "assets/${AnalyzerAssetSource.ANALYZER_DIR}"
    }
}
