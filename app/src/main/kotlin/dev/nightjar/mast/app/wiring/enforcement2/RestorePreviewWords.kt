package dev.nightjar.mast.app.wiring.enforcement2

import dev.nightjar.mast.core.api.action.ActionPlugin
import dev.nightjar.mast.core.api.model.policy.DesiredStateEntry
import dev.nightjar.mast.core.api.service.control.RestorePreviewItem
import dev.nightjar.mast.dal.api.plugin.SimSlot
import dev.nightjar.mast.policy.reconcile.diff.DesiredEncoder

/**
 * Gives the review before Restore everything its words. A journal value is hexadecimal bytes. The feature's
 * own value model, the encoder of the reconciler, says which bytes stand for the feature values "on" and
 * "off" of the action. A value that matches one of them gets that key. A value that matches none, or an
 * action that does not take the value, gets no key: the screen then shows no hex in the row.
 */
internal object RestorePreviewWords {
    private val FEATURE_VALUES = listOf("on", "off")
    private const val SOURCE = "read"

    /** [item] with its keys. Nothing else changes. */
    fun decorate(
        item: RestorePreviewItem,
        actions: Collection<ActionPlugin>,
        encoder: DesiredEncoder,
    ): RestorePreviewItem {
        val action = actions.firstOrNull { it.featureId == item.featureId && it.meta.id == item.actionId }
            ?: return item
        val sim = item.simIndex?.let(::SimSlot) ?: SimSlot.DEVICE
        return item.copy(
            currentKey = keyOf(action, encoder, item, sim, item.currentValue),
            stockKey = keyOf(action, encoder, item, sim, item.stockValue),
        )
    }

    private fun keyOf(
        action: ActionPlugin,
        encoder: DesiredEncoder,
        item: RestorePreviewItem,
        sim: SimSlot,
        hex: String?,
    ): String? {
        if (hex.isNullOrEmpty()) return null
        return FEATURE_VALUES.firstOrNull { key ->
            val entry = DesiredStateEntry(sim, item.featureId, key, SOURCE, computedMs = 0)
            try {
                encoder.encode(action, entry) == hex
            } catch (@Suppress("TooGenericExceptionCaught") e: RuntimeException) {
                false
            }
        }
    }
}
