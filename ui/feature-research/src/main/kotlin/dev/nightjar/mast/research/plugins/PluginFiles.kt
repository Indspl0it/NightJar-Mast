package dev.nightjar.mast.research.plugins

import android.content.Context
import android.net.Uri
import dagger.Binds
import dagger.Module
import dagger.hilt.InstallIn
import dagger.hilt.android.qualifiers.ApplicationContext
import dagger.hilt.components.SingletonComponent
import java.io.InputStream
import java.io.OutputStream
import java.io.Reader
import javax.inject.Inject

/** Opens a document that the user picked or created through the Storage Access Framework. */
interface PluginDocuments {
    /** The stream of [uri], or null when it cannot be opened. The caller closes it. */
    fun openRead(uri: Uri): InputStream?

    /** A stream that replaces the content of [uri], or null. The caller closes it. */
    fun openWrite(uri: Uri): OutputStream?

    /** The starter file text from the app assets, or null when it is missing. */
    fun template(): String?
}

/** [PluginDocuments] through the content resolver and the app assets. Every failure gives null. */
class ContentPluginDocuments @Inject constructor(
    @ApplicationContext private val context: Context,
) : PluginDocuments {
    override fun openRead(uri: Uri): InputStream? =
        runCatching { context.contentResolver.openInputStream(uri) }.getOrNull()

    override fun openWrite(uri: Uri): OutputStream? =
        runCatching { context.contentResolver.openOutputStream(uri, "wt") }.getOrNull()

    override fun template(): String? =
        runCatching { context.assets.open(TEMPLATE_ASSET).bufferedReader().use { it.readText() } }.getOrNull()

    companion object {
        const val TEMPLATE_ASSET: String = "plugins/template.yaml"
    }
}

/**
 * Reads at most [maxChars] characters of UTF-8 text. Null when the text is longer, so that a huge
 * file is never read into memory whole.
 */
fun readCapped(input: InputStream, maxChars: Int): String? {
    val reader: Reader = input.bufferedReader(Charsets.UTF_8)
    val out = StringBuilder()
    val buffer = CharArray(BUFFER)
    while (true) {
        val n = reader.read(buffer)
        if (n < 0) break
        out.appendRange(buffer, 0, n)
        if (out.length > maxChars) return null
    }
    return out.toString().removePrefix("\uFEFF")
}

private const val BUFFER = 8 * 1024

@Module
@InstallIn(SingletonComponent::class)
internal abstract class PluginFilesModule {
    @Binds
    abstract fun documents(documents: ContentPluginDocuments): PluginDocuments
}
