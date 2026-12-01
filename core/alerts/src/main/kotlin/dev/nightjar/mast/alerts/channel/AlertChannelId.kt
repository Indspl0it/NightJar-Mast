package dev.nightjar.mast.alerts.channel

/**
 * Notification channel IDs. These values are frozen. Android keeps a channel by its ID,
 * so a changed ID would leave the old channel behind with the old user settings.
 */
object AlertChannelId {
    const val LIKELY = "nj_likely"
    const val WORTH = "nj_worth"
    const val NORMAL = "nj_normal"
    const val DIGEST = "nj_digest"
    const val PROTECTION = "nj_protection"
    const val HEALTH = "nj_health"
    const val MONITORING = "nj_monitoring"
    const val RESEARCH = "nj_research"
    const val EXPORTS = "nj_exports"
}

/** Notification group keys. One key per SIM slot, so the alerts of one SIM stay together. */
object AlertGroupKey {
    private const val PREFIX = "nj_sim_"

    /** [slot] is the zero-based SIM slot index. */
    fun forSim(slot: Int): String = "$PREFIX$slot"
}
