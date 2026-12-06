package dev.nightjar.mast.store.crypto

/**
 * Whether the store database is encrypted with SQLCipher.
 *
 * The app decides it at build time: a release build always encrypts. A debug build can leave the
 * database as a plain SQLite file, so a developer can read it. [DatabaseModeGuard] moves a file of
 * the other mode aside at the start, so a change of this setting never opens a file with the wrong
 * mode and never deletes data.
 */
data class DatabaseEncryption(val enabled: Boolean) {
    companion object {
        /** The default: encrypted. */
        val ON: DatabaseEncryption = DatabaseEncryption(true)
    }
}
