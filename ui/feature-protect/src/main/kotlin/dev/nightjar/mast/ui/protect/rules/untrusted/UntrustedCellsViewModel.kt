package dev.nightjar.mast.ui.protect.rules.untrusted

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import dev.nightjar.mast.core.api.model.tower.TowerState
import dev.nightjar.mast.core.api.read.TimeSpan
import dev.nightjar.mast.core.api.read.TowerFilter
import dev.nightjar.mast.core.api.read.TowerReader
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onStart
import kotlinx.coroutines.flow.stateIn
import java.util.Optional
import javax.inject.Inject

/** The generation of a cell, read from the network type of its key. */
enum class CellGeneration { G2, G3, G4, G5, OTHER }

/**
 * One untrusted cell.
 *
 * @property cellKey The canonical cell key. It holds no location.
 * @property generation The generation of the cell.
 * @property cellId The cell ID of a cell with a decoded global ID, or null.
 * @property plmn The PLMN (mobile country and network code) of a cell with a decoded global ID, or null.
 * @property arfcn The channel number of a cell with no decoded global ID, or null.
 */
data class UntrustedCell(
    val cellKey: String,
    val generation: CellGeneration,
    val cellId: String?,
    val plmn: String?,
    val arfcn: String?,
)

/**
 * The state of the untrusted cells screen.
 *
 * @property loading True until the tower source answers.
 * @property available True when a tower source is bound and answered. False is neutral: the cells are
 *   not visible on this phone.
 * @property cells The cells that the user marked untrusted.
 */
data class UntrustedCellsUiState(
    val loading: Boolean = true,
    val available: Boolean = false,
    val cells: List<UntrustedCell> = emptyList(),
)

/**
 * The untrusted cells model. It lists the cells that the user marked untrusted. NightJar never marks a cell
 * itself, and this screen only reads. A cell is marked on its own Cell screen.
 */
@HiltViewModel
class UntrustedCellsViewModel internal constructor(towers: TowerReader?) : ViewModel() {
    @Inject
    internal constructor(towers: Optional<TowerReader>) : this(towers.orElse(null))

    private val cells: Flow<UntrustedCellsUiState> = towers?.towers(TowerFilter.ALL, ALL_TIME)
        ?.map { list ->
            UntrustedCellsUiState(
                loading = false,
                available = true,
                cells = list.filter { it.tower.state == TowerState.UNTRUSTED }.map { untrustedCellOf(it.tower.cellKey) },
            )
        }
        ?.catch { error ->
            if (error is CancellationException) throw error
            emit(UntrustedCellsUiState(loading = false, available = false))
        }
        ?.onStart { emit(UntrustedCellsUiState()) }
        ?: flowOf(UntrustedCellsUiState(loading = false, available = false))

    /** The single screen state. */
    val uiState: StateFlow<UntrustedCellsUiState> =
        cells.stateIn(viewModelScope, SharingStarted.WhileSubscribed(STOP_TIMEOUT_MS), UntrustedCellsUiState())

    private companion object {
        const val STOP_TIMEOUT_MS = 5_000L
        val ALL_TIME = TimeSpan(0L, Long.MAX_VALUE)
    }
}

/**
 * Reads a canonical cell key. A global key is `net:MCC-MNC:area:cell`. A local key is `net:L:arfcn:pci`.
 * A key that has neither form still gives a row, with no detail, so a marked cell never disappears.
 */
fun untrustedCellOf(cellKey: String): UntrustedCell {
    val parts = cellKey.split(':')
    val generation = when (parts.firstOrNull()) {
        "gsm" -> CellGeneration.G2
        "umts" -> CellGeneration.G3
        "lte" -> CellGeneration.G4
        "nr" -> CellGeneration.G5
        else -> CellGeneration.OTHER
    }
    val global = parts.size == GLOBAL_PARTS && parts[1].contains('-')
    val local = parts.size == GLOBAL_PARTS && !parts[1].contains('-')
    return UntrustedCell(
        cellKey = cellKey,
        generation = generation,
        cellId = if (global) parts[3] else null,
        plmn = if (global) parts[1] else null,
        arfcn = if (local) parts[2] else null,
    )
}

private const val GLOBAL_PARTS = 4
