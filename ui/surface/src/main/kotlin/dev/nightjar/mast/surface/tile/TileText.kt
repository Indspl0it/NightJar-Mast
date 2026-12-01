package dev.nightjar.mast.ui.surface.tile

import android.content.res.Resources
import androidx.annotation.DrawableRes
import androidx.annotation.StringRes
import dev.nightjar.mast.core.api.model.policy.Level
import dev.nightjar.mast.ui.surface.R

/** Turns a [TileModel] into the resources and texts of the tile. */
internal object TileText {

    @DrawableRes
    fun iconRes(icon: TileIcon): Int = when (icon) {
        TileIcon.CIRCLE -> R.drawable.ic_tile_circle
        TileIcon.TRIANGLE -> R.drawable.ic_tile_triangle
        TileIcon.BURST -> R.drawable.ic_tile_burst
        TileIcon.UNKNOWN -> R.drawable.ic_tile_unknown
    }

    @StringRes
    fun wordRes(word: TileWord): Int = when (word) {
        TileWord.ALL_CLEAR -> R.string.tile_word_all_clear
        TileWord.INFO -> R.string.tile_word_info
        TileWord.WORTH_A_LOOK -> R.string.tile_word_worth_a_look
        TileWord.LIKELY_ATTACK -> R.string.tile_word_likely_attack
        TileWord.LIMITED -> R.string.tile_word_limited
        TileWord.NOT_KNOWN -> R.string.tile_word_not_known
    }

    @StringRes
    fun levelRes(level: Level?): Int = when (level) {
        Level.WATCH -> R.string.tile_level_watch
        Level.GUARD -> R.string.tile_level_guard
        Level.LOCKDOWN -> R.string.tile_level_lockdown
        null -> R.string.tile_level_not_known
    }

    /** The subtitle text, for example "Prevent · Secure". */
    fun subtitle(resources: Resources, subtitle: TileSubtitle): String = when (subtitle) {
        TileSubtitle.NotKnown -> resources.getString(R.string.tile_subtitle_not_known)
        TileSubtitle.MonitoringOff -> resources.getString(R.string.tile_subtitle_monitoring_off)
        is TileSubtitle.LevelAndVerdict -> resources.getString(
            R.string.tile_subtitle_level_verdict,
            resources.getString(levelRes(subtitle.level)),
            resources.getString(wordRes(subtitle.word)),
        )
    }

    /** The label of the tile: the app name. */
    fun label(resources: Resources): String = resources.getString(R.string.tile_label)

    /** The verdict word that TalkBack reads as the tile state. */
    fun word(resources: Resources, model: TileModel): String = resources.getString(wordRes(model.word))

    /** The TalkBack text of the tile: app name, verdict word and subtitle. */
    fun contentDescription(resources: Resources, model: TileModel): String = resources.getString(
        R.string.tile_content_description,
        label(resources),
        word(resources, model),
        subtitle(resources, model.subtitle),
    )
}
