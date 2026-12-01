package dev.nightjar.mast.core.api.security

/**
 * Supplies the per-install salt that keys [IdHasher].
 *
 * The production provider creates 32 random bytes on first run, stores them encrypted under an
 * Android Keystore key and never exports them. The store module binds it together with the
 * database key. Tests use a fixed salt.
 *
 * Contract:
 * - [salt] returns exactly [SALT_BYTES] bytes. [IdHasher] rejects any other length.
 * - Every call returns the same value for the life of the install.
 * - The caller owns the returned array and may overwrite it. Return a fresh copy on each call.
 * - The first call can block on Keystore I/O. Do not call it on the main thread.
 * - If the salt cannot be read or created, throw. Never return a default or all-zero salt,
 *   because hashes made with a known salt can be reversed by a dictionary attack.
 *
 * @since apiLevel 1
 */
public fun interface SaltProvider {
    /** Returns a fresh copy of the 32-byte per-install salt. */
    public fun salt(): ByteArray

    public companion object {
        /** The required salt length in bytes. */
        public const val SALT_BYTES: Int = 32
    }
}
