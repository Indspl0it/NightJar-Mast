package dev.nightjar.mast.ui.design.icon

import androidx.compose.foundation.layout.size
import androidx.compose.foundation.text.BasicText
import androidx.compose.material3.LocalContentColor
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.scale
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.PlatformTextStyle
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.Font
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontVariation
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.LineHeightStyle
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.em
import dev.nightjar.mast.ui.design.R

/**
 * The two looks of a Material Symbols Rounded icon in this app.
 *
 * @property fill the font `FILL` axis: 0 is outlined, 1 is filled.
 * @property weight the font `wght` axis.
 */
enum class NjSymbolStyle(internal val fill: Float, internal val weight: Int) {
    /** Weight 400, fill 0. Every icon except the active navigation item. */
    Regular(fill = 0f, weight = 400),

    /** Weight 500, fill 1. The active navigation item. */
    Active(fill = 1f, weight = 500),
}

/**
 * Material Symbols Rounded, bundled as a subset font that holds only the icons the screens use.
 *
 * An icon is a ligature: the text `shield` draws the shield. A name outside [names] draws as plain
 * text, so use only these names. The font file is `res/font/material_symbols_rounded_subset.ttf`.
 */
object NjSymbols {
    /** The icon names the font holds. */
    val names: Set<String> = setOf(
        "add", "add_circle", "alarm", "alt_route", "apps", "arrow_back", "arrow_downward", "arrow_upward", "badge",
        "battery_5_bar", "block", "bluetooth", "bolt", "calculate", "calendar_month", "calendar_today",
        "call", "cancel", "cell_tower", "chat", "check", "check_box", "check_box_outline_blank",
        "check_circle", "chevron_left", "chevron_right", "circle", "close", "cloud_off", "code", "content_copy", "contrast",
        "data_object", "database", "delete", "description", "do_not_disturb_on", "done_all",
        "download_for_offline", "edit", "emergency", "error", "expand_less", "expand_more", "explore", "extension",
        "fingerprint", "flag", "folder", "folder_open", "gpp_maybe", "help", "hide_source", "history",
        "home", "hourglass_top", "info", "install_mobile", "ios_share", "keyboard_arrow_up", "lan",
        "language", "layers", "legend_toggle", "location_on", "lock", "lock_open", "mail", "manage_search", "map", "memory",
        "menu_book", "mic", "monitor_heart", "more_vert", "music_note", "my_location", "north_east",
        "notifications", "notifications_active", "notifications_off", "open_in_new", "pause", "person",
        "phone_forwarded", "phone_in_talk", "phonelink_lock", "photo_camera", "photo_library",
        "picture_as_pdf", "public", "radar", "radio_button_checked", "radio_button_unchecked",
        "receipt_long", "refresh", "remove", "remove_circle_outline", "replay", "restart_alt", "rule",
        "save", "schedule", "science", "search", "send", "sensors", "settings", "settings_backup_restore",
        "share", "shield", "shield_lock", "signal_cellular_alt", "signal_cellular_off", "sim_card", "sms",
        "south", "south_west", "subject", "swap_horiz", "swap_vert", "sync_problem", "tag", "task_alt", "terminal", "thumb_up",
        "timeline", "tune", "unfold_more", "verified", "verified_user", "view_timeline", "visibility",
        "visibility_off", "voicemail", "volume_up", "wb_twilight", "wifi", "wifi_1_bar", "wifi_calling", "work",
    )

    /** The icon drawn when a caller passes a name that the font does not hold. */
    const val FALLBACK: String = "help"

    /** Icons that point in a direction. They flip in a right-to-left layout. */
    val mirroredInRtl: Set<String> = setOf("arrow_back", "chevron_right", "phone_forwarded", "north_east", "south_west")

    /** [name] when the font holds it, else [FALLBACK]. A missing name never draws as plain text. */
    fun resolve(name: String): String = if (name in names) name else FALLBACK

    private val regular: FontFamily = family(NjSymbolStyle.Regular)
    private val active: FontFamily = family(NjSymbolStyle.Active)

    /** The font family for one [style]. */
    fun fontFamily(style: NjSymbolStyle = NjSymbolStyle.Regular): FontFamily = when (style) {
        NjSymbolStyle.Regular -> regular
        NjSymbolStyle.Active -> active
    }

    private fun family(style: NjSymbolStyle): FontFamily = FontFamily(
        Font(
            resId = R.font.material_symbols_rounded_subset,
            weight = FontWeight(style.weight),
            variationSettings = FontVariation.Settings(
                FontVariation.weight(style.weight),
                FontVariation.Setting("FILL", style.fill),
            ),
        ),
    )
}

/** Replaces an unset, negative or not-a-number size with [default]. */
internal fun safeIconSize(size: Dp, default: Dp = 24.dp): Dp =
    if (size == Dp.Unspecified || size.value.isNaN()) default else size.coerceAtLeast(0.dp)

/**
 * Draws one Material Symbols Rounded icon.
 *
 * @param name a name from [NjSymbols.names], for example `shield`. An unknown name draws the `help` icon.
 * @param contentDescription what TalkBack reads. Use `null` when text beside the icon already says the
 * same thing, so TalkBack skips the icon. A blank text counts as `null`.
 * @param size icon size. The default is 24 dp. A negative or unset size is corrected. The size does not
 * grow with the font scale. Direction icons flip in a right-to-left layout.
 * @param color icon colour. Pass a theme token. The default is the current content colour.
 * @param style [NjSymbolStyle.Regular] or [NjSymbolStyle.Active].
 */
@Composable
fun NjSymbol(
    name: String,
    contentDescription: String?,
    modifier: Modifier = Modifier,
    size: Dp = 24.dp,
    color: Color = LocalContentColor.current,
    style: NjSymbolStyle = NjSymbolStyle.Regular,
) {
    val iconSize = safeIconSize(size)
    val fontSize = with(LocalDensity.current) { iconSize.toSp() }
    val shown = NjSymbols.resolve(name)
    val flip = shown in NjSymbols.mirroredInRtl && LocalLayoutDirection.current == LayoutDirection.Rtl
    val semanticsModifier = if (contentDescription.isNullOrBlank()) {
        Modifier.clearAndSetSemantics {}
    } else {
        Modifier.semantics { this.contentDescription = contentDescription }
    }
    // The symbol font puts the glyph box at the bottom of a 1.2 em line (ascent 1056, descent 96 of 960 units).
    // Bottom alignment keeps the glyph box on the 1 em line; centring would push it 0.1 em low.
    BasicText(
        text = shown,
        modifier = modifier.size(iconSize).then(if (flip) Modifier.scale(scaleX = -1f, scaleY = 1f) else Modifier).then(semanticsModifier),
        style = TextStyle(
            fontFamily = NjSymbols.fontFamily(style),
            fontSize = fontSize,
            lineHeight = 1.em,
            lineHeightStyle = LineHeightStyle(LineHeightStyle.Alignment.Bottom, LineHeightStyle.Trim.None),
            platformStyle = PlatformTextStyle(includeFontPadding = false),
            letterSpacing = 0.em,
            color = color,
            textAlign = TextAlign.Center,
            fontFeatureSettings = "liga",
        ),
        softWrap = false,
        maxLines = 1,
    )
}
