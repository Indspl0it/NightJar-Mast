package dev.nightjar.mast.ui.protect.shield

/**
 * Remembers which rules screen opened the next shield sheet.
 *
 * A sheet shows over the screen that opened it and is not on the back stack. When that screen is
 * the home of the feature, the "Open the rules" link would open the same screen a second time, so
 * the sheet hides the link. The rules screen calls [opened] just before it opens the sheet. The
 * sheet calls [take] once when it starts, which also clears the value.
 */
internal object ShieldOrigin {
    @Volatile
    private var from: ShieldHome? = null

    /** Records that [home] is about to open a sheet. */
    fun opened(home: ShieldHome) {
        from = home
    }

    /** The screen that opened this sheet, or null when it was not a rules screen. Clears it. */
    fun take(): ShieldHome? = from.also { from = null }
}
