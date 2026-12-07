package dev.nightjar.mast.ui.onboarding.howitworks

import androidx.annotation.StringRes
import androidx.compose.foundation.layout.Column
import androidx.compose.runtime.Composable
import androidx.compose.ui.res.stringResource
import dev.nightjar.mast.ui.design.component.kit.NjCard
import dev.nightjar.mast.ui.design.component.kit.NjRow
import dev.nightjar.mast.ui.design.component.kit.NjSectionLabel
import dev.nightjar.mast.ui.design.icon.NjSymbol
import dev.nightjar.mast.ui.design.theme.NjMastTheme
import dev.nightjar.mast.ui.onboarding.R

/** The groups of the limits page, in page order. */
enum class LimitGroup(@StringRes val title: Int) {
    CANT_SEE(R.string.how_group_cant_see),
    CANT_STOP(R.string.how_group_cant_stop),
    FOOLED(R.string.how_group_fooled),
    READ_ALERTS(R.string.how_group_read_alerts),
}

/**
 * One honest limit. [key] is the repository key of the limit in the public limits text. [title] names
 * the limit in a few words, and [text] is its short form, copied word for word from that text.
 * [icon] is the symbol at the start of the row.
 */
data class HonestLimit(
    val key: String,
    val group: LimitGroup,
    @StringRes val title: Int,
    @StringRes val text: Int,
    val icon: String,
)

/** Every honest limit, grouped as the limits page shows them. */
object HonestLimits {
    /** All ten limits, in page order. */
    val all: List<HonestLimit> = listOf(
        HonestLimit(
            "passive_localisation",
            LimitGroup.CANT_SEE,
            R.string.limit_passive_localisation_title,
            R.string.limit_passive_localisation,
            "my_location",
        ),
        HonestLimit(
            "core_network_queries",
            LimitGroup.CANT_SEE,
            R.string.limit_core_network_queries_title,
            R.string.limit_core_network_queries,
            "lan",
        ),
        HonestLimit(
            "phy_tracking",
            LimitGroup.CANT_SEE,
            R.string.limit_phy_tracking_title,
            R.string.limit_phy_tracking,
            "sensors",
        ),
        HonestLimit(
            "carrier_internal",
            LimitGroup.CANT_SEE,
            R.string.limit_carrier_internal_title,
            R.string.limit_carrier_internal,
            "language",
        ),
        HonestLimit(
            "answers_before_action",
            LimitGroup.CANT_STOP,
            R.string.limit_answers_before_action_title,
            R.string.limit_answers_before_action,
            "bolt",
        ),
        HonestLimit(
            "overshadowing",
            LimitGroup.FOOLED,
            R.string.limit_overshadowing_title,
            R.string.limit_overshadowing,
            "layers",
        ),
        HonestLimit(
            "cloned_tower",
            LimitGroup.FOOLED,
            R.string.limit_cloned_tower_title,
            R.string.limit_cloned_tower,
            "content_copy",
        ),
        HonestLimit(
            "silent_modem_exploit",
            LimitGroup.FOOLED,
            R.string.limit_silent_modem_exploit_title,
            R.string.limit_silent_modem_exploit,
            "memory",
        ),
        HonestLimit(
            "modem_visibility",
            LimitGroup.READ_ALERTS,
            R.string.limit_modem_visibility_title,
            R.string.limit_modem_visibility,
            "lock",
        ),
        HonestLimit(
            "evidence_not_proof",
            LimitGroup.READ_ALERTS,
            R.string.limit_evidence_not_proof_title,
            R.string.limit_evidence_not_proof,
            "rule",
        ),
    )

    /** The limits of [group]. */
    fun of(group: LimitGroup): List<HonestLimit> = all.filter { it.group == group }
}

/**
 * The limits as one card per group: a group label, then one row per limit with its symbol, its
 * title and its short text. The limits page of the intro and the limits page of the guide both
 * show it, so the two pages never differ.
 */
@Composable
internal fun LimitGroups() {
    val iconColor = NjMastTheme.colors.text2
    LimitGroup.entries.forEach { group ->
        Column {
            NjSectionLabel(title = stringResource(group.title))
            NjCard(flush = true) {
                HonestLimits.of(group).forEach { limit ->
                    NjRow(
                        title = stringResource(limit.title),
                        sub = stringResource(limit.text),
                        lead = { NjSymbol(name = limit.icon, contentDescription = null, color = iconColor) },
                    )
                }
            }
        }
    }
}
