package dev.nightjar.mast.dal.registry.chipset

import dev.nightjar.mast.dal.registry.profile.AssetRead
import dev.nightjar.mast.dal.registry.profile.ProfileAssetSource
import java.io.File

/** The bundled chipset files for tests: the real files of the profiles module, read with the production loader. */
object ChipsetTestData {

    /** The folder of the bundled chipset assets. */
    val chipsetsDir: File by lazy { find("profiles/src/main/assets/chipsets") }

    /** The folder of the bundled assets of the profiles module. */
    val assetsDir: File by lazy { find("profiles/src/main/assets") }

    /** A catalog of the bundled chipset files. Fails the test when one of them is not valid. */
    fun bundled(): ChipsetCatalog {
        val load = ChipsetCatalog.load(directorySource(assetsDir), verifier = null, requireSignature = false)
        check(load.rejected.isEmpty()) { "A bundled chipset file is not valid: ${load.rejected}" }
        return ChipsetCatalog.of(load.chipsets)
    }

    /** The bundled family with this id. */
    fun family(id: String): ChipsetData = checkNotNull(bundled().get(id)) { "No bundled chipset family: $id" }

    /** An asset source over a folder: `list(dir)` lists the folder `dir` below [root], `read` reads below it too. */
    fun directorySource(root: File): ProfileAssetSource = object : ProfileAssetSource {
        override fun list(dir: String): List<String> = File(root, dir).list()?.toList().orEmpty()

        override fun read(path: String, maxBytes: Int): AssetRead {
            val file = File(root, path)
            if (!file.isFile) return AssetRead.Absent
            if (file.length() > maxBytes) return AssetRead.TooLarge
            return AssetRead.Bytes(file.readBytes())
        }
    }

    private fun find(relative: String): File {
        var dir: File? = File("").absoluteFile
        while (dir != null) {
            val candidate = File(dir, relative)
            if (candidate.isDirectory) return candidate
            dir = dir.parentFile
        }
        error("$relative not found above ${File("").absolutePath}")
    }
}
