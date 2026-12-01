package dev.nightjar.mast.ui.surface.widget

import android.content.res.Resources
import androidx.annotation.StringRes
import dev.nightjar.mast.ui.surface.R
import dev.nightjar.mast.ui.surface.tile.TileText
import dev.nightjar.mast.ui.surface.tile.TileWord

/** The texts of the widget. */
internal object WidgetText {

    @StringRes
    fun wordRes(word: TileWord): Int = when (word) {
        TileWord.ALL_CLEAR -> R.string.widget_word_all_clear
        TileWord.INFO -> R.string.widget_word_info
        TileWord.WORTH_A_LOOK -> R.string.widget_word_worth_a_look
        TileWord.LIKELY_ATTACK -> R.string.widget_word_likely_attack
        TileWord.LIMITED -> R.string.widget_word_limited
        TileWord.NOT_KNOWN -> R.string.widget_word_not_known
    }

    @StringRes
    fun netRes(net: WidgetNet): Int = when (net) {
        WidgetNet.FIVE_G -> R.string.widget_net_5g
        WidgetNet.FOUR_G -> R.string.widget_net_4g
        WidgetNet.THREE_G -> R.string.widget_net_3g
        WidgetNet.TWO_G -> R.string.widget_net_2g
        WidgetNet.SATELLITE -> R.string.widget_net_satellite
        WidgetNet.WIFI_CALLING -> R.string.widget_net_wifi_calling
        WidgetNet.NO_SERVICE -> R.string.widget_net_no_service
        WidgetNet.NOT_KNOWN -> R.string.widget_net_not_known
    }

    @StringRes
    fun healthRes(health: WidgetHealth): Int = when (health) {
        WidgetHealth.LIVE -> R.string.widget_health_live
        WidgetHealth.LIMITED -> R.string.widget_health_limited
        WidgetHealth.BLIND -> R.string.widget_health_blind
        WidgetHealth.STARTING -> R.string.widget_health_starting
        WidgetHealth.OFF -> R.string.widget_health_off
        WidgetHealth.NOT_KNOWN -> R.string.widget_health_not_known
    }

    fun word(resources: Resources, word: TileWord): String = resources.getString(wordRes(word))

    /**
     * The network text of a 4x2 SIM row: the network type, and the band after it when known. The
     * text wraps at the space. A network type that is not known shows no band.
     */
    fun wideNetLabel(resources: Resources, sim: WidgetSim): String = when {
        sim.band != null && sim.net != WidgetNet.NOT_KNOWN -> resources.getString(R.string.widget_net_with_band, resources.getString(netRes(sim.net)), sim.band)
        else -> resources.getString(netRes(sim.net))
    }

    /** The network text for TalkBack. It is the same as the row text. */
    fun netSpoken(resources: Resources, sim: WidgetSim): String = wideNetLabel(resources, sim)

    /**
     * The footer of the 4x2 size, for example "Detect · checked 14:02", or null when neither the
     * level nor the time is known. [formatTime] turns epoch milliseconds into the clock text.
     */
    fun footer(resources: Resources, model: WidgetModel, formatTime: (Long) -> String): String? {
        val minute = model.checkedMinute
        val level = model.level
        val time = minute?.let { formatTime(it * 60_000L) }
        return when {
            level != null && time != null -> resources.getString(
                R.string.widget_footer_level_checked,
                resources.getString(TileText.levelRes(level)),
                time,
            )
            time != null -> resources.getString(R.string.widget_footer_checked, time)
            level != null -> resources.getString(TileText.levelRes(level))
            else -> null
        }
    }

    /** "SIM 1" for slot 0. */
    fun simLabel(resources: Resources, slot: Int): String =
        resources.getString(R.string.widget_sim_label, slot.coerceAtLeast(0) + 1)

    /** "1" for slot 0: the SIM chip of a 4x2 SIM row, where "SIM 1" does not fit. */
    fun simNumber(resources: Resources, slot: Int): String =
        resources.getString(R.string.widget_sim_number, slot.coerceAtLeast(0) + 1)

    /** The TalkBack text of the whole widget. */
    fun contentDescription(resources: Resources, model: WidgetModel): String =
        resources.getString(R.string.widget_content_description, word(resources, model.word))

    /** The TalkBack text of one SIM row: label, network type and verdict word. */
    fun simContentDescription(resources: Resources, sim: WidgetSim): String = resources.getString(
        R.string.widget_sim_content_description,
        simLabel(resources, sim.slot),
        netSpoken(resources, sim),
        word(resources, sim.word),
    )
}
