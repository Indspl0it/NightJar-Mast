package dev.nightjar.mast.core.api.ui.fakes

import androidx.compose.foundation.layout.Box
import androidx.compose.runtime.Composable
import androidx.compose.runtime.SideEffect
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import dev.nightjar.mast.core.api.ui.UiContribution
import dev.nightjar.mast.core.api.ui.UiContributionSlot
import dev.nightjar.mast.core.api.ui.UiContributionState
import dev.nightjar.mast.dal.api.capability.CapabilityId
import dev.nightjar.mast.dal.api.plugin.PluginMeta

/**
 * Test double for [UiContribution]. It draws one empty layout node that carries [tag], so a
 * Compose test can find it. It records the state of every composition for assertions.
 *
 * This is the only fake that needs an Android runtime: it composes. Use Robolectric in tests.
 *
 * @property tag Test tag of the drawn node. Default: `uic-` followed by the id in [meta].
 * @property slot Slot this contribution fills.
 * @property order Sort position inside the slot.
 * @property meta Plug-in metadata.
 * @since apiLevel 1
 */
public class FakeUiContribution(
    override val slot: UiContributionSlot = UiContributionSlot.STATUS_BELOW_CHECKS,
    override val order: Int = 0,
    override val meta: PluginMeta = defaultMeta(),
    public val tag: String = tagFor(meta.id),
) : UiContribution {

    private val recorded = mutableListOf<UiContributionState>()

    /**
     * Every state that [Content] received, in composition order.
     *
     * @since apiLevel 1
     */
    public val contentStates: List<UiContributionState>
        get() = recorded.toList()

    /**
     * Number of times [Content] ran.
     *
     * @since apiLevel 1
     */
    public val contentCalls: Int
        get() = recorded.size

    /**
     * Forget all recorded states.
     *
     * @since apiLevel 1
     */
    public fun reset() {
        recorded.clear()
    }

    @Composable
    override fun Content(state: UiContributionState) {
        // Recorded after a successful composition, so the list matches what the screen shows.
        SideEffect { recorded.add(state) }
        Box(modifier = Modifier.testTag(tag))
    }

    /**
     * @since apiLevel 1
     */
    public companion object {
        /**
         * Test tag for a contribution with plug-in id [id]: `uic-` followed by the id.
         *
         * @since apiLevel 1
         */
        public fun tagFor(id: String): String = "uic-$id"

        /**
         * Metadata for a fake that needs and provides no capability.
         *
         * @since apiLevel 1
         */
        public fun defaultMeta(
            id: String = "fake.ui_contribution",
            requires: Set<CapabilityId> = emptySet(),
        ): PluginMeta = PluginMeta(
            id = id,
            version = 1,
            apiLevels = 1..1,
            requires = requires,
            provides = emptySet(),
        )
    }
}
