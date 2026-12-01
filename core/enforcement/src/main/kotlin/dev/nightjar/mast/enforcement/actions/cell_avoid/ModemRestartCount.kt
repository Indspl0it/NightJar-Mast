package dev.nightjar.mast.enforcement.actions.cell_avoid

/**
 * A number that goes up each time the modem restarts (and each time the phone boots). A cell bar
 * of the modem is gone after a restart, so the action stores this number with each bar. A bar
 * with an older number is not in force, and the reconciler applies it again while the mark stays.
 *
 * The app raises the number from the modem restart event. There is no timer.
 */
fun interface ModemRestartCount {
    /** The current number. It never goes down while the app runs. */
    fun count(): Long

    companion object {
        /** A phone with no restart signal: a bar never counts as lost. */
        val NONE: ModemRestartCount = ModemRestartCount { 0L }
    }
}
