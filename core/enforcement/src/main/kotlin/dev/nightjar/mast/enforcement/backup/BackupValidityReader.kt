package dev.nightjar.mast.enforcement.backup

/** Tells whether a valid backup exists for the current modem build. [BackupOrchestrator] is one. */
fun interface BackupValidityReader {
    suspend fun validity(): BackupValidity
}
