package dev.nightjar.mast.ui.protect.home.vm

import kotlinx.coroutines.flow.Flow

/**
 * Tells the Protect screen whether the modem logs of this phone are encrypted. Then the encryption
 * state of a SIM can be out of sight, and the allowed grid marks it as a neutral fact. The app binds
 * it from the matched device profile.
 */
fun interface ProtectModemLogsSource {
    /** True while the modem logs of this phone are encrypted. */
    fun encrypted(): Flow<Boolean>
}
