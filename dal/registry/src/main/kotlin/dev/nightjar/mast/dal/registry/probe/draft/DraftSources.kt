package dev.nightjar.mast.dal.registry.probe.draft

/**
 * The facts that only the draft needs, on top of the capability probe sources. The app implements
 * it with root shell reads and the bridge. Every function only reads. A function that cannot answer
 * returns null, and the draft then records the fact as unknown.
 */
interface DraftSources {
    /** The lines of `service list`, or null when it did not answer. */
    suspend fun serviceList(): List<String>?

    /** The HAL entries of the vendor interface manifest, or null when it could not be read. */
    suspend fun vintfHals(): List<VintfHal>?

    /** The identity of the modem message database on the device, or null when it is not known. */
    suspend fun qdbIdentity(): QdbIdentity?

    /** How the bridge binary is signed, or null when the app cannot tell. */
    suspend fun bridgeIntegrity(): BridgeIntegrity?

    /** True when the app build is debuggable. */
    val appDebuggable: Boolean
}

/**
 * The identity of the modem message database.
 *
 * @property guid The database GUID: 32 lower case hexadecimal characters, or null.
 * @property sha256 The SHA-256 of the database file: 64 lower case hexadecimal characters, or null.
 * @property buildId The modem build that the database belongs to, or null.
 * @property path The database path on its source, for example `image/<platform>/qdsp6m.qdb`, or null.
 */
data class QdbIdentity(val guid: String?, val sha256: String?, val buildId: String?, val path: String?)

/**
 * How the bridge binary is signed.
 *
 * @property releaseSigned True when the bridge carries a valid release signature. Null: unknown.
 * @property debugKey True when the bridge is signed with a debug key. Null: unknown.
 */
data class BridgeIntegrity(val releaseSigned: Boolean?, val debugKey: Boolean?)
