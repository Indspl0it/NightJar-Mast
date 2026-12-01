package dev.nightjar.mast.ui.onboarding.howitworks

import androidx.annotation.StringRes
import dev.nightjar.mast.ui.onboarding.R

/** The groups of the limits page, in page order. */
enum class LimitGroup(@StringRes val title: Int) {
    CANT_SEE(R.string.how_group_cant_see),
    CANT_STOP(R.string.how_group_cant_stop),
    FOOLED(R.string.how_group_fooled),
    READ_ALERTS(R.string.how_group_read_alerts),
}

/**
 * One honest limit. [key] is the repository key of the limit in the public limits text, and [text]
 * is its short form, copied word for word.
 */
data class HonestLimit(val key: String, val group: LimitGroup, @StringRes val text: Int)

/** Every honest limit, grouped as the limits page shows them. */
object HonestLimits {
    /** All ten limits, in page order. */
    val all: List<HonestLimit> = listOf(
        HonestLimit("passive_localisation", LimitGroup.CANT_SEE, R.string.limit_passive_localisation),
        HonestLimit("core_network_queries", LimitGroup.CANT_SEE, R.string.limit_core_network_queries),
        HonestLimit("phy_tracking", LimitGroup.CANT_SEE, R.string.limit_phy_tracking),
        HonestLimit("carrier_internal", LimitGroup.CANT_SEE, R.string.limit_carrier_internal),
        HonestLimit("answers_before_action", LimitGroup.CANT_STOP, R.string.limit_answers_before_action),
        HonestLimit("overshadowing", LimitGroup.FOOLED, R.string.limit_overshadowing),
        HonestLimit("cloned_tower", LimitGroup.FOOLED, R.string.limit_cloned_tower),
        HonestLimit("silent_modem_exploit", LimitGroup.FOOLED, R.string.limit_silent_modem_exploit),
        HonestLimit("modem_visibility", LimitGroup.READ_ALERTS, R.string.limit_modem_visibility),
        HonestLimit("evidence_not_proof", LimitGroup.READ_ALERTS, R.string.limit_evidence_not_proof),
    )

    /** The limits of [group]. */
    fun of(group: LimitGroup): List<HonestLimit> = all.filter { it.group == group }
}
