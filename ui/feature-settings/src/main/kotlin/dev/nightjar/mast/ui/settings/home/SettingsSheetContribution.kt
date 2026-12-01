package dev.nightjar.mast.ui.settings.home

import androidx.compose.runtime.Composable
import kotlinx.coroutines.flow.Flow

/** The in-screen sheets that rows of the Settings screen open. */
enum class SettingsSheetKey {
    /** "Keep history": retention choices and wipe. */
    HISTORY,

    /** "Map data": map boxes, download state, update policy and the request log. */
    MAP_DATA,

    /** "Pinned data": raw modem data that retention keeps, with free one and free all. */
    PINNED_DATA,

    /** "App lock": the lock switch and the relock delay. */
    APP_LOCK,
}

/**
 * One in-screen sheet of the Settings screen, contributed through a Hilt `@IntoSet` binding.
 *
 * The Settings screen has no code for a sheet. A row whose sheet has no contribution says "Not
 * available yet" and does not open.
 */
interface SettingsSheetContribution {
    /** The row that opens this sheet. One contribution per key. */
    val key: SettingsSheetKey

    /** The second line of the row, already in the user's language. Null while it is not known. */
    val summary: Flow<String?>

    /** The sheet. [onClose] closes it; system back closes it too. */
    @Composable
    fun Content(onClose: () -> Unit)
}
