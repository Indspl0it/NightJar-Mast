package dev.nightjar.mast.dal.api.provider

import dev.nightjar.mast.dal.api.model.MaskSet
import kotlin.time.Duration

/**
 * One command for the [ModemCommandChannel]. Every command reads data or changes logging only.
 *
 * @since apiLevel 1
 */
public sealed interface ModemCommand {
    /** Reads the modem version text. It serves the modem build check. */
    public data object Verno : ModemCommand

    /** Reads the extended modem build identifier. It serves the decoder match check. */
    public data object ExtBuildId : ModemCommand

    /**
     * Sends one read request to a modem service. The channel refuses a request that is not on the
     * read allow-list of the device profile. It serves the modem console capability.
     *
     * @property service The service number.
     * @property msgId The message number in the service.
     * @property tlvs The request parameters as type-length-value bytes.
     */
    public data class ServiceRead(public val service: Int, public val msgId: Int, public val tlvs: ByteArray) :
        ModemCommand {
        override fun equals(other: Any?): Boolean {
            if (this === other) return true
            if (other !is ServiceRead) return false
            return service == other.service && msgId == other.msgId && tlvs.contentEquals(other.tlvs)
        }

        override fun hashCode(): Int = (service * 31 + msgId) * 31 + tlvs.contentHashCode()

        override fun toString(): String = "ServiceRead(service=$service, msgId=$msgId, tlvs=${tlvs.size} bytes)"
    }

    /**
     * Reads the metadata of one modem file. It serves the modem file read capability.
     *
     * @property path The absolute path. The channel refuses a path that is not on the allow-list.
     */
    public data class EfsStat(public val path: String) : ModemCommand

    /**
     * Reads one modem file. It serves the modem file read capability.
     *
     * @property path The absolute path. The channel refuses a path that is not on the allow-list.
     */
    public data class EfsRead(public val path: String) : ModemCommand

    /**
     * Lists one modem directory. It serves the modem file read capability.
     *
     * @property dir The absolute path. The channel refuses a path that is not on the allow-list.
     */
    public data class EfsList(public val dir: String) : ModemCommand

    /**
     * Applies a named set of modem log masks. It serves the log mask control.
     *
     * @property name The mask set.
     */
    public data class ApplyMaskSet(public val name: MaskSet) : ModemCommand

    /** Restores the log masks that were active before the first [ApplyMaskSet]. */
    public data object RestoreMasks : ModemCommand

    /**
     * Starts a raw capture for a fixed time. It serves the capture window capability.
     *
     * @property window The capture length. The capture stops at the end of the window.
     */
    public data class StartCapture(public val window: Duration) : ModemCommand

    /** Stops a running capture before the end of its window. */
    public data object StopCapture : ModemCommand

    /**
     * Copies modem partitions to a backup directory before any modem setting change. It serves
     * the partition backup capability. It only reads the partitions.
     *
     * @property partitions The partition names from the device profile.
     * @property destDir The app-private directory for the backup files.
     */
    public data class PartitionBackup(public val partitions: List<String>, public val destDir: String) :
        ModemCommand

    /** Reads the run state of the modem processor. It serves the modem crash detection. */
    public data object RemoteprocState : ModemCommand

    /** Lists the processes that hold a connection to the modem. It serves the modem client audit. */
    public data object SocketAudit : ModemCommand

    /** Checks that the channel answers. It serves the capability probe. */
    public data object Probe : ModemCommand
}
