package dev.nightjar.mast.alerts.system

/** The two kinds of alert about NightJar itself that the user can switch off in Notifications. */
enum class SelfAlertKind {
    /** A protection change that was held, failed or ran without a saved old value, and a lost service. */
    PROTECTION_CHANGES,

    /** A part of monitoring that should run and has stopped. */
    MONITORING_PROBLEMS,
}

/**
 * Tells the system notices whether the user wants a kind of alert about NightJar itself. The check
 * reads a stored switch, so it never blocks. A notice of a switched-off kind is not posted.
 */
fun interface SelfAlertGate {
    /** True when notices of [kind] may post. */
    fun allows(kind: SelfAlertKind): Boolean

    companion object {
        /** The gate when no switch is stored: every kind posts. */
        val ALLOW_ALL: SelfAlertGate = SelfAlertGate { true }
    }
}

/** The kind of [notice], or null for a notice that has no switch. */
internal fun SystemNotice.selfAlertKind(): SelfAlertKind? = when (this) {
    is SystemNotice.ChangeFailed -> SelfAlertKind.PROTECTION_CHANGES
    is SystemNotice.HealthDegraded -> SelfAlertKind.MONITORING_PROBLEMS
    else -> null
}
