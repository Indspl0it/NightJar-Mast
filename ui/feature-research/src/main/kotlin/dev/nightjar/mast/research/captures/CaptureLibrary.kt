package dev.nightjar.mast.research.captures

import dagger.BindsOptionalOf
import dagger.Module
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import dev.nightjar.mast.research.replay.data.ImportedCapture
import kotlinx.coroutines.flow.Flow

/** Where a saved capture comes from. */
enum class CaptureKind {
    /** A slice that the Live log saved ("Save last 5 minutes"). */
    LIVE_LOG,

    /** A file that the user imported for Replay or Rule test. */
    IMPORTED,
}

/**
 * One saved capture on this phone.
 *
 * @property id A stable ID, unique among captures.
 * @property name The name the list shows: a slice name or the imported file name.
 * @property savedAtMs When the capture was saved, wall clock.
 * @property bytes The size on this phone. Never negative.
 * @property replay The same capture as a Replay file source, or null when Replay cannot read it.
 */
data class SavedCapture(
    val id: String,
    val name: String,
    val kind: CaptureKind,
    val savedAtMs: Long,
    val bytes: Long,
    val replay: ImportedCapture? = null,
)

/**
 * The saved captures of this phone. The recorder module binds it. The slices stay encrypted on this
 * phone: the library decrypts a slice only when it hands it to the share sheet.
 */
interface CaptureLibrary {
    /** Every saved capture, newest first. Emits again after each change. */
    fun captures(): Flow<List<SavedCapture>>

    /** Deletes capture [id] and its file. False when it was not there or could not be deleted. */
    suspend fun delete(id: String): Boolean

    /**
     * A content location that the share sheet can read for capture [id], or null when the capture is
     * gone or cannot be prepared.
     */
    suspend fun shareLocation(id: String): String?
}

/** Where the developer export is. */
sealed interface DevExport {
    data object Idle : DevExport

    data object Running : DevExport

    /** The file is ready to share. [location] is the exporter's location of the file. */
    data class Ready(val location: String) : DevExport

    /** Nothing was in the time span. */
    data object Empty : DevExport

    data object Failed : DevExport

    /** No exporter is in this build. */
    data object NotAvailable : DevExport
}

/** The capture sources. Until the recorder module binds them, the Captures screen says so. */
@Module
@InstallIn(SingletonComponent::class)
internal abstract class CaptureSourcesModule {
    @BindsOptionalOf
    abstract fun library(): CaptureLibrary
}
