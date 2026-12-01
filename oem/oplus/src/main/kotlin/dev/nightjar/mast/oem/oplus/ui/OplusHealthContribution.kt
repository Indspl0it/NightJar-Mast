package dev.nightjar.mast.oem.oplus.ui

import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.res.stringResource
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.nightjar.mast.core.api.ui.UiContribution
import dev.nightjar.mast.core.api.ui.UiContributionSlot
import dev.nightjar.mast.core.api.ui.UiContributionState
import dev.nightjar.mast.dal.api.plugin.CORE_API_LEVEL
import dev.nightjar.mast.dal.api.plugin.PluginMeta
import dev.nightjar.mast.oem.oplus.ext.OplusExtension
import dev.nightjar.mast.ui.design.component.kit.NjCard
import dev.nightjar.mast.ui.design.component.kit.NjRow
import javax.inject.Inject

/**
 * The Health card "OPLUS extras" below the SIM cards: key log on or off, RIL extensions found or
 * not found. It shows nothing while the OPLUS extension is not active (another device profile).
 */
class OplusHealthContribution @Inject constructor(private val extension: OplusExtension) : UiContribution {
    override val meta: PluginMeta = PluginMeta(
        id = OplusHealthSummary.CONTRIBUTION_ID,
        version = 1,
        apiLevels = CORE_API_LEVEL..CORE_API_LEVEL,
        requires = emptySet(),
        provides = emptySet(),
    )

    override val slot: UiContributionSlot = UiContributionSlot.HEALTH_BELOW_SIM

    override val order: Int = ORDER

    @Composable
    override fun Content(state: UiContributionState) {
        val active by extension.active.collectAsStateWithLifecycle()
        if (active == null) return
        OplusHealthCard(OplusHealthSummary.fromAvailable(state.availableCapabilities))
    }

    private companion object {
        /** After the LSPosed card (100). */
        const val ORDER = 200
    }
}

/** The stateless OPLUS extras card. Each part is a text row, so colour carries no meaning. */
@Composable
fun OplusHealthCard(summary: OplusHealthSummary) {
    NjCard {
        NjRow(title = stringResource(OplusHealthSummary.TITLE))
        NjRow(title = stringResource(summary.keyLogText))
        NjRow(title = stringResource(summary.rilText))
    }
}
