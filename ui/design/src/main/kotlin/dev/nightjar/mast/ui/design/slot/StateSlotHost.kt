package dev.nightjar.mast.ui.design.slot

import androidx.compose.foundation.layout.Box
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.key
import androidx.compose.ui.Modifier

/**
 * One contribution to a state slot, as plain UI fields. The app adapts each contributed state slot
 * provider to one entry: it collects the provider's visibility and passes its content.
 *
 * @property id the stable provider ID. It breaks ties between equal priorities.
 * @property slot the slot ID, for example `status.banner`. The host ignores entries of other slots.
 * @property priority the higher value wins.
 * @property visible true when the provider wants to show now, false when not, and null while the
 * app does not know yet (for example before the first value arrives).
 * @property content draws the provider's state.
 */
@Immutable
data class StateSlotEntry(
    val id: String,
    val slot: String,
    val priority: Int,
    val visible: Boolean?,
    val content: @Composable () -> Unit,
)

/**
 * Picks the entry that [StateSlotHost] shows for [slot] from [entries].
 *
 * The rules, in this order:
 * 1. Entries of other slots do not count.
 * 2. Entries go from the highest priority to the lowest. Equal priorities go by ascending ID. Two
 *    entries with the same ID and priority keep their input order, so the first one counts.
 * 3. The first visible entry wins.
 * 4. An entry whose visibility is not known yet stops the search, and the result is null. A lower
 *    entry, for example a calm one, must not show while a higher one can still need the slot.
 *
 * The result is null when no entry is visible, so the slot shows nothing.
 */
fun selectStateSlotEntry(slot: String, entries: List<StateSlotEntry>): StateSlotEntry? {
    val ordered = entries
        .filter { it.slot == slot }
        .sortedWith(compareByDescending<StateSlotEntry> { it.priority }.thenBy { it.id })
    for (entry in ordered) {
        when (entry.visible) {
            true -> return entry
            null -> return null
            false -> Unit
        }
    }
    return null
}

/**
 * State slot host: draws the content of the one entry that [selectStateSlotEntry] picks for [slot].
 * Screens put one host where a state banner or an empty state goes, and each new state adds an entry
 * without screen changes. When no entry is visible, the host draws nothing.
 */
@Composable
fun StateSlotHost(
    slot: String,
    entries: List<StateSlotEntry>,
    modifier: Modifier = Modifier,
) {
    val chosen = selectStateSlotEntry(slot, entries) ?: return
    Box(modifier = modifier) {
        key(chosen.id) { chosen.content() }
    }
}
