package dev.nightjar.mast.store.export.bundle

import android.content.ClipData
import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.core.content.FileProvider
import java.io.File

/** The file provider of the export folder. A subclass, so its manifest entry cannot clash with another provider. */
class ExportFileProvider : FileProvider()

/**
 * Hands an export file to the Android share sheet. This is the only way an export leaves the app:
 * the user picks the target app, and the app never sends the file anywhere itself.
 *
 * The evidence bundle and the developer export both use it. The file must be in the export folder
 * (`cacheDir/exports/`), the only folder that the file provider shares.
 */
object ShareHelper {
    /** The file provider authority. */
    const val AUTHORITY: String = "dev.nightjar.mast.exports"

    /** The name of the export root in `res/xml/export_paths.xml`. Keep the two the same. */
    private const val ROOT_NAME: String = "exports"

    /** The type of a zip bundle. */
    const val ZIP_MIME: String = "application/zip"

    /** The export folder of [context]. */
    fun exportDir(context: Context): File = File(context.cacheDir, ExportFiles.DIR_NAME)

    /** The content URI of [file]. Throws [IllegalArgumentException] for a file outside the export folder. */
    fun uriFor(context: Context, file: File): Uri {
        require(ExportFiles(exportDir(context)).contains(file)) { "Only files in the export folder can be shared" }
        require(file.isFile) { "The export file does not exist" }
        // The same URI that FileProvider.getUriForFile makes for a direct child of the export root
        // (content://<authority>/<root name>/<encoded file name>). It is built here because the
        // library check compares paths with '/' and fails on a host with another separator. The
        // check above already holds the file to the export folder.
        return Uri.Builder()
            .scheme("content")
            .authority(AUTHORITY)
            .encodedPath(Uri.encode(ROOT_NAME) + '/' + Uri.encode(file.name))
            .build()
    }

    /**
     * The share sheet intent for [file]: a chooser around `ACTION_SEND` with read access to the
     * content URI only. Start it from an activity, or add `FLAG_ACTIVITY_NEW_TASK` from elsewhere.
     */
    fun shareIntent(context: Context, file: File, mimeType: String = ZIP_MIME, chooserTitle: CharSequence? = null): Intent =
        shareIntent(uriFor(context, file), mimeType, chooserTitle)

    /** The share sheet intent for a content [uri] of this provider, for example from an export notice. */
    fun shareIntent(uri: Uri, mimeType: String = ZIP_MIME, chooserTitle: CharSequence? = null): Intent {
        require(uri.scheme == "content" && uri.authority == AUTHORITY) { "Only export content URIs can be shared" }
        val send = Intent(Intent.ACTION_SEND).apply {
            type = mimeType
            putExtra(Intent.EXTRA_STREAM, uri)
            clipData = ClipData.newRawUri(null, uri)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        return Intent.createChooser(send, chooserTitle).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
    }
}
