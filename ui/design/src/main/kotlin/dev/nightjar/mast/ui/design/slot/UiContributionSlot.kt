package dev.nightjar.mast.ui.design.slot

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.key
import androidx.compose.ui.Modifier
import dev.nightjar.mast.ui.design.theme.NjMastTheme

/** The most extension cards that one slot shows. More cards are dropped and counted. */
const val MAX_CONTRIBUTIONS_PER_SLOT: Int = 8

/**
 * One OEM extension card, as plain UI fields. The app adapts each contributed UI contribution to
 * one entry: it checks the required capabilities and passes the content with the state.
 *
 * @property id the stable contribution ID. It breaks ties between equal orders.
 * @property slot the slot ID, for example `status.below_checks`. Other slots ignore the entry.
 * @property order lower values show first.
 * @property available true only when every required capability is available now. False or unknown
 * hides the card.
 * @property content draws the card in the host theme.
 */
@Immutable
data class UiContributionEntry(
    val id: String,
    val slot: String,
    val order: Int,
    val available: Boolean,
    val content: @Composable () -> Unit,
)

/**
 * The cards that [UiContributionSlot] shows for [slot].
 *
 * @property shown the cards in display order.
 * @property dropped how many available cards are not shown because of [MAX_CONTRIBUTIONS_PER_SLOT].
 */
@Immutable
data class SlotContributions(val shown: List<UiContributionEntry>, val dropped: Int)

/**
 * Picks the cards for [slot]: entries of that slot that are available, sorted by ascending order
 * and then ID. A duplicate ID keeps only its first entry in that order. At most
 * [MAX_CONTRIBUTIONS_PER_SLOT] cards show; the rest are counted in `dropped`. Entries with a blank
 * ID do not show, because the host cannot keep them apart.
 */
fun contributionsFor(slot: String, entries: List<UiContributionEntry>): SlotContributions {
    val usable = entries
        .asSequence()
        .filter { it.slot == slot && it.available && it.id.isNotBlank() }
        .sortedWith(compareBy<UiContributionEntry> { it.order }.thenBy { it.id })
        .distinctBy { it.id }
        .toList()
    val shown = usable.take(MAX_CONTRIBUTIONS_PER_SLOT)
    return SlotContributions(shown, dropped = usable.size - shown.size)
}

/**
 * UI contribution slot: draws the OEM extension cards for [slotId] in a column with the kit gap.
 * When no card is available, it draws nothing, not even an empty gap.
 */
@Composable
fun UiContributionSlot(
    slotId: String,
    contributions: List<UiContributionEntry>,
    modifier: Modifier = Modifier,
) {
    val cards = contributionsFor(slotId, contributions).shown
    if (cards.isEmpty()) return
    Column(
        modifier = modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(NjMastTheme.spacing.screenGap),
    ) {
        cards.forEach { card -> key(card.id) { card.content() } }
    }
}
