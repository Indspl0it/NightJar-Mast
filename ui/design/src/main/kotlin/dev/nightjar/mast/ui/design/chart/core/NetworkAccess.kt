package dev.nightjar.mast.ui.design.chart.core

/** Whether the phone may use a network type. */
enum class NetworkAccess {
    /** The phone may use this network type. */
    Allowed,

    /** NightJar blocks this network type. */
    Blocked,
}
