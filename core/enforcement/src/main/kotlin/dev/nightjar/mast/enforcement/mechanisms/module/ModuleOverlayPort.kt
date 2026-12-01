package dev.nightjar.mast.enforcement.mechanisms.module

import dev.nightjar.mast.dal.api.plugin.TxnId

/**
 * The configuration overlays of the boot module, set and cleared through the bridge. The bridge
 * checks the overlay name, the keys and the values against its allow-list, keeps the stock file
 * and writes the overlay; the module binds it at the next boot. The app binds this port to the
 * bridge client.
 */
interface ModuleOverlayPort {
    /** Sets [values] in the overlay [name] (for example `gps_conf`) inside the journal transaction [txn]. */
    suspend fun set(name: String, values: Map<String, String>, txn: TxnId): OverlayReply

    /** Removes the overlay [name], so the next boot uses the stock file. Never waits for a call. */
    suspend fun clear(name: String, txn: TxnId): OverlayReply
}

/** The answer of the bridge to one overlay request. */
sealed interface OverlayReply {
    /** The bridge wrote or removed the overlay. [readback] holds each edited key with its value. */
    data class Done(val readback: Map<String, String>) : OverlayReply

    /**
     * No overlay is possible on this phone: the boot module is not installed (`no_module`), or the
     * device profile names no file of the overlay that exists (`target_not_found`).
     */
    data class Unavailable(val code: String) : OverlayReply

    /** The bridge refused the request, with its error code (for example `key_not_allowed`). */
    data class Refused(val code: String) : OverlayReply

    /** The request failed and the overlay is as before, with the error code. */
    data class Failed(val code: String) : OverlayReply

    /** The bridge did not answer: the overlay may or may not be written. */
    data class Unknown(val detail: String) : OverlayReply
}
