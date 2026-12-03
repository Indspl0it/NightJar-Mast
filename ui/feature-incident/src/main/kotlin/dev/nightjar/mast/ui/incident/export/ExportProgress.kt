package dev.nightjar.mast.ui.incident.export

import kotlinx.coroutines.flow.StateFlow

/** Where the file in progress is. The exporter reports each step as it happens; nothing polls. */
sealed interface ExportProgress {
    /** The records of the range are read: [records] so far. The total is not known. */
    data class Reading(val records: Long) : ExportProgress

    /** The single file is made from the records. */
    data object Writing : ExportProgress

    /** The finished file is copied into the Documents folder. */
    data object Saving : ExportProgress

    /** The file is in the Documents folder. */
    data object Saved : ExportProgress

    /** The file is ready, but the copy into the Documents folder failed. */
    data object SaveFailed : ExportProgress
}

/** The folder in Documents where the exporter keeps the finished files. */
const val EXPORT_SAVE_FOLDER: String = "Documents/NightJar/Mast"

/** The steps of the export in progress, or null when none ran yet. The app binds it. */
interface ExportProgressSource {
    val progress: StateFlow<ExportProgress?>
}
