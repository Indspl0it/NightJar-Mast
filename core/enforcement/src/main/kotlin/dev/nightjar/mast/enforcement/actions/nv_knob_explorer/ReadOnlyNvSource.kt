package dev.nightjar.mast.enforcement.actions.nv_knob_explorer

import dev.nightjar.mast.dal.api.model.NvEntry
import dev.nightjar.mast.dal.api.model.NvReadResult
import dev.nightjar.mast.dal.api.model.NvStat
import dev.nightjar.mast.dal.api.provider.NvStore

/**
 * The only view of the modem file system that the explorer has: list, stat and read. It has no
 * change operation, so no code in this folder can change a modem file.
 */
interface ReadOnlyNvSource {
    /** Every entry of [dir]. The backend reads all directory pages of the bridge before it returns. */
    suspend fun list(dir: String): List<NvEntry>

    /** The metadata of [path], or null when it does not exist. */
    suspend fun stat(path: String): NvStat?

    /** The content of [path]. */
    suspend fun read(path: String): NvReadResult
}

/** Gives the read operations of [this] store, and nothing else. */
fun NvStore.readOnly(): ReadOnlyNvSource {
    val store = this
    return object : ReadOnlyNvSource {
        override suspend fun list(dir: String): List<NvEntry> = store.list(dir)

        override suspend fun stat(path: String): NvStat? = store.stat(path)

        override suspend fun read(path: String): NvReadResult = store.read(path)
    }
}

/**
 * The carrier default of a modem file, from the operator configuration (MCFG) that the modem
 * loaded. The backend reads it; this folder only compares it.
 */
fun interface CarrierDefaults {
    /** The carrier default of [path]. */
    suspend fun defaultOf(path: String): CarrierDefault
}

/** The carrier default of one modem file. */
sealed interface CarrierDefault {
    /** The operator configuration sets [bytes]. */
    class Value(val bytes: ByteArray) : CarrierDefault {
        override fun equals(other: Any?): Boolean =
            this === other || (other is Value && bytes.contentEquals(other.bytes))

        override fun hashCode(): Int = bytes.contentHashCode()

        override fun toString(): String = "Value(${bytes.size} bytes)"
    }

    /** The operator configuration does not set this file, so the firmware default applies. */
    data object NotSet : CarrierDefault

    /** The default cannot be read now. [reason] is a short key. */
    data class Unknown(val reason: String) : CarrierDefault
}
