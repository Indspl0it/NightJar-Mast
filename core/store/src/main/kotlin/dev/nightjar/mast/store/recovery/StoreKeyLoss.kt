package dev.nightjar.mast.store.recovery

import kotlinx.coroutines.flow.StateFlow

/**
 * Tells whether a store key is lost: a store secret is missing or cannot be unwrapped, and the
 * store holds data keyed with it. A corrupt database file does not count.
 *
 * In this state the stored data cannot be read on this phone. A retry cannot bring the key back,
 * and the database recovery cannot help, because the file itself is healthy. The only way on is
 * "start fresh" ([dev.nightjar.mast.store.wipe.SecureWiper.startFresh]).
 */
interface StoreKeyLoss {
    /** True after a store key loss was reported, until the next database open works. */
    val storeKeyLost: StateFlow<Boolean>
}
