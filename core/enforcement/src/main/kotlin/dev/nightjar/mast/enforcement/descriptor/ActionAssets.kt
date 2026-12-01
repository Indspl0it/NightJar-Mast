package dev.nightjar.mast.enforcement.descriptor

import android.content.res.AssetManager
import java.io.File
import java.io.IOException
import java.io.InputStream

/**
 * One entry directly inside the action folder.
 *
 * @property name A name that is unique in its source, for example `actions/block_2g.yaml`. The
 *   loader uses it in every message, so a rejected file is easy to find.
 * @property fileName The last part of the path, for example `block_2g.yaml`. The loader matches
 *   the glob against it.
 */
class ActionAsset(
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
 * Where the loader finds action descriptors. A source lists every entry directly inside the action
 * folder and does not filter them. The loader applies the glob (`*.yaml`) itself, so the schema
 * file in the same folder is never read as a descriptor.
 */
fun interface ActionAssetSource {
    /**
     * Returns every entry directly inside the action folder. An absent folder gives an empty list.
     *
     * @throws IOException when the folder exists but cannot be listed.
     */
    @Throws(IOException::class)
    fun list(): List<ActionAsset>

    companion object {
        /** The asset folder that holds the action descriptors. */
        const val ACTION_DIR: String = "actions"
    }
}

/**
 * Lists `assets/actions/` of the installed app. The Android build merges the assets of every
 * module into the app, so this one folder holds the descriptors of all actions.
 */
class AssetManagerActionSource(private val assets: AssetManager) : ActionAssetSource {
    override fun list(): List<ActionAsset> {
        val names = assets.list(ActionAssetSource.ACTION_DIR) ?: return emptyList()
        return names.map { fileName ->
            val path = "${ActionAssetSource.ACTION_DIR}/$fileName"
            ActionAsset(path, fileName) { assets.open(path, AssetManager.ACCESS_STREAMING) }
        }
    }
}

/**
 * Lists the files directly inside [directory], for example `src/main/assets/actions` in the unit
 * test that checks every bundled descriptor. An absent folder gives an empty list.
 */
class DirectoryActionSource(private val directory: File) : ActionAssetSource {
    override fun list(): List<ActionAsset> {
        if (!directory.exists()) return emptyList()
        val files = directory.listFiles() ?: throw IOException("The folder $directory cannot be listed.")
        return files.filter { it.isFile }.sortedBy { it.name }.map { file ->
            ActionAsset("${directory.path}${File.separator}${file.name}", file.name) { file.inputStream() }
        }
    }
}
