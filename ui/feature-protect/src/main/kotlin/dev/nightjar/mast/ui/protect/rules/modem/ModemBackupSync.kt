package dev.nightjar.mast.ui.protect.rules.modem

/**
 * Copies the backup that the bridge writer uses (the complete backup for the current modem build)
 * into the backup list, when the list does not have it yet. A backup made outside the app, or by an
 * app run that could not store its rows, then shows on the screen too. The app binds it to the
 * bridge backup status. It never starts a backup.
 */
fun interface ModemBackupSync {
    /**
     * Adds the missing rows. It never throws but cancellation; a failure adds nothing.
     *
     * @return true when the bridge answered, so an empty backup list is the whole truth. False when
     *   the bridge did not answer (it is not up yet): the list can then miss a backup that exists,
     *   and the screen must not say that there is none.
     */
    suspend fun sync(): Boolean
}
