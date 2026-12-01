package dev.nightjar.mast.detection.analyzers.common

import java.util.Optional

/**
 * The kernel subsystem names of the modem processor on this device, as a subsystem restart names
 * them in a modem crash event.
 *
 * The names are device data: they come from the selected device profile, never from analyzer code.
 * An analyzer that reads modem restarts takes this as an optional binding. With no binding, or an
 * empty set (an unknown device), no restart is taken as a modem restart, so the reason stays
 * unavailable instead of guessing.
 */
fun interface ModemSubsystems {
    /** The names, lower case. Empty when the device profile does not know them. */
    fun names(): Set<String>

    companion object {
        /** True when [subsystem] (trimmed, any case) is one of the names of [source]. */
        fun matches(source: Optional<ModemSubsystems>, subsystem: String): Boolean {
            val names = source.map { it.names() }.orElse(emptySet())
            return names.isNotEmpty() && subsystem.trim().lowercase() in names
        }
    }
}
