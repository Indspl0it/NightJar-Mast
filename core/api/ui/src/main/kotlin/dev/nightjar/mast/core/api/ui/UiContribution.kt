package dev.nightjar.mast.core.api.ui

import androidx.compose.runtime.Composable
import dev.nightjar.mast.dal.api.plugin.Plugin

/**
 * A plug-in that adds one card to a fixed place on a host screen.
 *
 * A vendor extension or a feature module supplies a contribution through a Hilt `@IntoSet`
 * binding of this interface. No contribution is added to a central list. The host screen
 * collects the set, keeps the contributions for its [slot], and shows them in ascending [order].
 *
 * The host does not show a contribution when a capability in [meta] `requires` is not available.
 * The host also refuses a contribution whose [meta] `apiLevels` does not contain the current
 * core API level.
 *
 * A contribution gets its data only through [UiContributionState] and the core API. It never
 * reads a data source directly.
 *
 * @since apiLevel 1
 */
public interface UiContribution : Plugin {
    /**
     * The place on a host screen where this contribution is shown.
     *
     * @since apiLevel 1
     */
    public val slot: UiContributionSlot

    /**
     * The position of this contribution in its slot. The host shows lower values first. When
     * two contributions have the same value, the host sorts them by [meta] `id`.
     *
     * @since apiLevel 1
     */
    public val order: Int

    /**
     * Draws the contribution for [state].
     *
     * The host calls this function only when every capability in [meta] `requires` is available.
     * The contribution uses the host theme and does not set its own colours.
     *
     * @since apiLevel 1
     */
    @Composable
    public fun Content(state: UiContributionState)
}
