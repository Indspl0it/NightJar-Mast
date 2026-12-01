package dev.nightjar.mast.dal.registry.profile

import android.content.res.AssetManager
import java.io.FileNotFoundException
import java.io.IOException
import java.io.InputStream

/** The result of [ProfileAssetSource.read]. */
sealed interface AssetRead {
    /** The file content. */
    class Bytes(val bytes: ByteArray) : AssetRead

    /** The file does not exist. */
    data object Absent : AssetRead

    /** The file is larger than the limit. Nothing past the limit was read. */
    data object TooLarge : AssetRead

    /**
     * The read did not complete.
     *
     * @property reason A short technical reason for the Health screen and logs.
     */
    data class Failed(val reason: String) : AssetRead
}

/** Read-only access to the bundled data files. Tests use an in-memory source. */
interface ProfileAssetSource {
    /** The names (not paths) of the entries in folder [dir]. An absent folder gives an empty list. Never throws. */
    fun list(dir: String): List<String>

    /** Reads file [path] if it has at most [maxBytes] bytes. Never throws. */
    fun read(path: String, maxBytes: Int): AssetRead
}

/** Reads the data files from the APK assets. */
class AndroidAssetProfileSource(private val assets: AssetManager) : ProfileAssetSource {
    override fun list(dir: String): List<String> = try {
        assets.list(dir)?.toList().orEmpty()
    } catch (e: IOException) {
        emptyList()
    }

    override fun read(path: String, maxBytes: Int): AssetRead = try {
        assets.open(path, AssetManager.ACCESS_STREAMING).use { readBounded(it, maxBytes) }
    } catch (e: FileNotFoundException) {
        AssetRead.Absent
    } catch (e: IOException) {
        AssetRead.Failed(e.javaClass.simpleName)
    }
}

/**
 * Reads at most [maxBytes] bytes from [input]. Gives [AssetRead.TooLarge] as soon as one more byte
 * is present, so a large file never fills memory.
 */
internal fun readBounded(input: InputStream, maxBytes: Int): AssetRead {
    require(maxBytes >= 0) { "maxBytes must not be negative: $maxBytes" }
    val buffer = ByteArray(maxBytes)
    var filled = 0
    while (filled < maxBytes) {
        val n = input.read(buffer, filled, maxBytes - filled)
        if (n < 0) return AssetRead.Bytes(buffer.copyOf(filled))
        filled += n
    }
    return if (input.read() < 0) AssetRead.Bytes(buffer) else AssetRead.TooLarge
}
