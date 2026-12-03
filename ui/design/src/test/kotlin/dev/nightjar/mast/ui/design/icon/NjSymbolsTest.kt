package dev.nightjar.mast.ui.design.icon

import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.google.common.truth.Truth.assertThat
import java.io.File
import org.junit.Test

/** The symbol font subset holds every icon the design screens use. */
class NjSymbolsTest {

    /** Every icon ligature the design screens use, plus the three the plan adds. */
    private val requiredIcons = listOf(
        "add", "arrow_back", "arrow_downward", "arrow_upward", "badge", "battery_5_bar", "block", "bolt",
        "calendar_month", "call", "cell_tower", "chat", "check", "check_circle", "chevron_right", "cloud_off",
        "description", "done_all", "emergency", "expand_more", "fingerprint", "help", "history",
        "install_mobile", "ios_share", "keyboard_arrow_up", "lan", "language", "layers", "location_on", "lock",
        "mail", "map", "memory", "mic", "monitor_heart", "music_note", "my_location", "north_east",
        "notifications", "phone_forwarded", "phonelink_lock", "photo_camera", "picture_as_pdf", "receipt_long",
        "remove", "replay", "restart_alt", "rule", "science", "search", "sensors", "settings", "share", "shield",
        "shield_lock", "signal_cellular_off", "sim_card", "sms", "south", "south_west", "terminal", "timeline",
        "tune", "visibility", "voicemail",
    )

    private val fontFile = File("src/main/res/font/material_symbols_rounded_subset.ttf")

    @Test
    fun nameListHoldsEveryDesignIconAndTheThreeExtras() {
        assertThat(NjSymbols.names).containsAtLeastElementsIn(requiredIcons)
        assertThat(NjSymbols.names).containsAtLeast("emergency", "restart_alt", "install_mobile")
    }

    @Test
    fun nameListHoldsEveryIconOfTheRedesignMockups() {
        val redesignIcons = listOf(
            "add_circle", "alarm", "apps", "bluetooth", "calculate", "calendar_today", "cancel", "check_box",
            "check_box_outline_blank", "chevron_left", "circle", "close", "code", "contrast", "data_object",
            "database", "delete", "do_not_disturb_on", "download_for_offline", "edit", "error", "expand_less",
            "extension", "flag", "folder", "folder_open", "gpp_maybe", "hide_source", "home", "hourglass_top",
            "info", "legend_toggle", "lock_open", "menu_book", "more_vert", "notifications_active",
            "notifications_off", "open_in_new", "pause", "person", "phone_in_talk", "photo_library", "public",
            "radar", "radio_button_checked", "radio_button_unchecked", "refresh", "remove_circle_outline", "save",
            "schedule", "send", "settings_backup_restore", "signal_cellular_alt", "subject", "swap_horiz",
            "swap_vert", "sync_problem", "tag", "unfold_more", "verified", "verified_user", "view_timeline",
            "visibility_off", "wb_twilight", "wifi", "wifi_1_bar", "wifi_calling", "work",
            "alt_route", "content_copy", "explore", "manage_search", "task_alt", "volume_up",
        )
        assertThat(NjSymbols.names).containsAtLeastElementsIn(redesignIcons)
    }

    @Test
    fun nameListHoldsOnlyLowerCaseSnakeNames() {
        NjSymbols.names.forEach { assertThat(it).matches("[a-z][a-z0-9_]*") }
    }

    @Test
    fun fontFileIsASmallTrueTypeFontWithLigatureAndVariationTables() {
        val bytes = fontFile.readBytes()
        assertThat(bytes.size).isGreaterThan(1_000)
        assertThat(bytes.size).isLessThan(200_000)
        assertThat(bytes.copyOfRange(0, 4)).isEqualTo(byteArrayOf(0, 1, 0, 0))
        val text = String(bytes, Charsets.ISO_8859_1)
        listOf("GSUB", "fvar", "glyf").forEach { tag -> assertThat(text).contains(tag) }
    }

    @Test
    fun styleAxesMatchTheSpecification() {
        assertThat(NjSymbolStyle.Regular.fill).isEqualTo(0f)
        assertThat(NjSymbolStyle.Regular.weight).isEqualTo(400)
        assertThat(NjSymbolStyle.Active.fill).isEqualTo(1f)
        assertThat(NjSymbolStyle.Active.weight).isEqualTo(500)
    }

    @Test
    fun eachStyleHasItsOwnFontFamily() {
        assertThat(NjSymbols.fontFamily(NjSymbolStyle.Regular))
            .isNotEqualTo(NjSymbols.fontFamily(NjSymbolStyle.Active))
    }

    @Test
    fun unknownNameResolvesToTheHelpIcon() {
        assertThat(NjSymbols.resolve("not_an_icon")).isEqualTo("help")
        assertThat(NjSymbols.resolve("")).isEqualTo("help")
        assertThat(NjSymbols.resolve("shield")).isEqualTo("shield")
        assertThat(NjSymbols.names).contains(NjSymbols.FALLBACK)
    }

    @Test
    fun directionIconsAreInTheFontAndMirrorInRtl() {
        assertThat(NjSymbols.names).containsAtLeastElementsIn(NjSymbols.mirroredInRtl)
        assertThat(NjSymbols.mirroredInRtl).containsAtLeast("arrow_back", "chevron_right")
        assertThat(NjSymbols.mirroredInRtl).doesNotContain("shield")
    }

    @Test
    fun badSizesAreCorrected() {
        assertThat(safeIconSize(Dp.Unspecified)).isEqualTo(24.dp)
        assertThat(safeIconSize(Dp(Float.NaN))).isEqualTo(24.dp)
        assertThat(safeIconSize((-5).dp)).isEqualTo(0.dp)
        assertThat(safeIconSize(0.dp)).isEqualTo(0.dp)
        assertThat(safeIconSize(40.dp)).isEqualTo(40.dp)
    }
}
