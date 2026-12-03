package dev.nightjar.mast.app.wiring.export

import android.content.ContentResolver
import android.content.ContentValues
import android.provider.MediaStore
import dev.nightjar.mast.ui.incident.export.EXPORT_SAVE_FOLDER
import dev.nightjar.mast.ui.incident.export.ExportProgress
import dev.nightjar.mast.ui.incident.export.ExportProgressSource
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import java.io.File
import java.io.IOException

/** The steps of the export in progress. The exporter writes, the export sheet reads. */
class ExportProgressHub : ExportProgressSource {
    private val state = MutableStateFlow<ExportProgress?>(null)

    override val progress: StateFlow<ExportProgress?> get() = state

    fun report(step: ExportProgress?) {
        state.value = step
    }
}

/**
 * Copies a finished export file into the Documents folder ([EXPORT_SAVE_FOLDER]) through the media
 * store. It needs no storage permission: the app owns the entries it makes. The entry is hidden
 * (pending) until the copy ends, so no other app sees a partial file, and a failed copy removes it.
 */
class DocumentsExportSaver(private val resolver: ContentResolver) {

    /** True when the whole file is in the folder. The disk work blocks: call it from the IO dispatcher. */
    fun save(file: File): Boolean {
        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, file.name)
            put(MediaStore.MediaColumns.MIME_TYPE, mimeTypeOf(file.name))
            put(MediaStore.MediaColumns.RELATIVE_PATH, EXPORT_SAVE_FOLDER)
            put(MediaStore.MediaColumns.IS_PENDING, 1)
        }
        val collection = MediaStore.Files.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
        val entry = try {
            resolver.insert(collection, values)
        } catch (e: RuntimeException) {
            null
        } ?: return false
        return try {
            val out = resolver.openOutputStream(entry) ?: throw IOException("The entry cannot be opened.")
            out.use { target -> file.inputStream().use { it.copyTo(target) } }
            val done = ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) }
            resolver.update(entry, done, null, null)
            true
        } catch (e: IOException) {
            removeQuietly(entry)
            false
        } catch (e: RuntimeException) {
            removeQuietly(entry)
            false
        }
    }

    private fun removeQuietly(entry: android.net.Uri) {
        try {
            resolver.delete(entry, null, null)
        } catch (ignored: RuntimeException) {
            // The pending entry stays hidden and the media store removes it later.
        }
    }

    companion object {
        /** The media type of an export file named [name], from its extension. */
        fun mimeTypeOf(name: String): String = when (name.substringAfterLast('.', "").lowercase()) {
            "pdf" -> "application/pdf"
            "txt" -> "text/plain"
            "pcap" -> "application/vnd.tcpdump.pcap"
            else -> "application/zip"
        }
    }
}
