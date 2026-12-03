package dev.nightjar.mast.app.help

import android.content.res.AssetManager
import java.io.FileNotFoundException
import java.io.IOException
import java.io.InputStream

/** Where the bundled help files come from: the APK assets, or a folder in a test. */
fun interface HelpFileSource {
    /** The file at the asset [path], or null when the APK does not hold it. */
    fun open(path: String): InputStream?
}

/** The APK assets. Reading them needs no network and no permission. */
class AssetHelpFileSource(private val assets: AssetManager) : HelpFileSource {
    override fun open(path: String): InputStream? = try {
        assets.open(path, AssetManager.ACCESS_STREAMING)
    } catch (_: FileNotFoundException) {
        null
    } catch (_: IOException) {
        null
    }
}

/** A help page, read from the bundled files. */
sealed interface HelpDocument {
    /** The page that was asked for. */
    val page: String

    /** The page is bundled and read. */
    data class Loaded(override val page: String, val blocks: List<HelpBlock>) : HelpDocument

    /** The page is not a bundled page, or its file is missing or cannot be read. */
    data class Missing(override val page: String) : HelpDocument
}

/** Reads bundled help pages and images. It only reads files. It never opens a network connection. */
class HelpLoader(private val files: HelpFileSource) {

    /** The page [page]. An unknown name, a missing file or a read error gives [HelpDocument.Missing]. */
    fun load(page: String): HelpDocument {
        val asset = HelpPages.assetFor(page) ?: return HelpDocument.Missing(page)
        val bytes = readBounded(asset, MAX_PAGE_BYTES) ?: return HelpDocument.Missing(page)
        return HelpDocument.Loaded(page, HelpMarkdown.parse(bytes.toString(Charsets.UTF_8)))
    }

    /** The bytes of the bundled image at [asset], or null when it is missing, too large or unreadable. */
    fun image(asset: String): ByteArray? {
        if (!asset.startsWith(HelpPages.IMAGE_DIR + "/") || ".." in asset.split('/')) return null
        return readBounded(asset, MAX_IMAGE_BYTES)
    }

    /** Up to [limit] bytes of [asset]. A larger file reads as null, so a broken asset cannot fill memory. */
    private fun readBounded(asset: String, limit: Int): ByteArray? = try {
        files.open(asset)?.use { stream ->
            val bytes = stream.readNBytes(limit + 1)
            if (bytes.size > limit) null else bytes
        }
    } catch (_: IOException) {
        null
    } catch (_: SecurityException) {
        null
    }

    companion object {
        /** The largest page file that the viewer reads, in bytes. */
        const val MAX_PAGE_BYTES: Int = HelpMarkdown.MAX_CHARS * 4

        /** The largest image file that the viewer reads, in bytes. */
        const val MAX_IMAGE_BYTES: Int = 4 * 1024 * 1024
    }
}
