package dev.nightjar.mast.core.api.ui

import androidx.compose.runtime.Composable
import kotlinx.coroutines.flow.Flow

/**
 * A state view that a feature adds to a fixed place on a host screen, for example the call
 * banner or the empty timeline.
 *
 * A feature supplies a provider through a Hilt `@IntoSet` binding of this interface. It never edits
 * the screen file. For each [slot], the host shows only one provider: the visible provider with the
 * highest [priority]. When two visible providers have the same priority, the host shows the one
 * with the lower [id]. [HIGHEST_FIRST] gives this order.
 *
 * Each [id] is unique in its slot. The host throws [IllegalArgumentException] when two providers
 * in one slot have the same [id].
 *
 * A provider gets its data only through the core API. It never reads a data source directly.
 *
 * @since apiLevel 1
 */
public interface StateSlotProvider {
    /**
     * The stable ID of this provider, for example `call_banner`. The ID is unique in its [slot].
     * The host uses it to break a tie in [priority].
     *
     * @since apiLevel 1
     */
    public val id: String

    /**
     * The place on a host screen where this provider is shown.
     *
     * @since apiLevel 1
     */
    public val slot: StateSlotKey

    /**
     * The rank of this provider in its slot. A higher value wins.
     *
     * @since apiLevel 1
     */
    public val priority: Int

    /**
     * Emits true while the state of this provider applies, and false when it does not apply.
     *
     * The flow emits its current value on collection. The host does not call [Content] while the
     * latest value is false.
     *
     * A provider is not visible until its flow emits the first value. When the flow fails, the
     * provider is not visible.
     *
     * @since apiLevel 1
     */
    public val visible: Flow<Boolean>

    /**
     * Draws the state view.
     *
     * The host calls this function only while this provider is the winner of its slot. The
     * provider uses the host theme and does not set its own colours.
     *
     * @since apiLevel 1
     */
    @Composable
    public fun Content()

    /** @since apiLevel 1 */
    public companion object {
        /**
         * Sorts providers in the order the host picks them: highest [priority] first, then
         * ascending [id].
         *
         * @since apiLevel 1
         */
        public val HIGHEST_FIRST: Comparator<StateSlotProvider> =
            compareByDescending<StateSlotProvider> { it.priority }.thenBy { it.id }
    }
}
