package dev.nightjar.mast.dal.registry.probe.checks

import dev.nightjar.mast.dal.api.model.CommandOutcome
import dev.nightjar.mast.dal.api.plugin.RefuseReason
import dev.nightjar.mast.dal.api.provider.ModemCommand
import dev.nightjar.mast.dal.api.provider.ModemCommandChannel
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.coroutines.cancellation.CancellationException
import kotlin.time.Duration

/**
 * The modem commands that the probe may send. They only read data or set and restore the log
 * masks: the version request, the extended build identifier, the modem file metadata read and
 * directory list (the file system hello, stat, open-directory, read-directory and close
 * requests), the log mask set and the log mask restore.
 */
internal object ReadOnlyProbeCommands {
    /** The names of the allowed commands, as [nameOf] gives them. */
    val ALLOWED_NAMES: Set<String> =
        setOf("verno", "ext_build_id", "efs_stat", "efs_list", "apply_mask_set", "restore_masks")

    /** True when the probe may send [command]. */
    fun isAllowed(command: ModemCommand): Boolean = nameOf(command) in ALLOWED_NAMES

    /** A stable name for [command]. It never contains a path or a payload. */
    fun nameOf(command: ModemCommand): String = when (command) {
        ModemCommand.Verno -> "verno"
        ModemCommand.ExtBuildId -> "ext_build_id"
        is ModemCommand.EfsStat -> "efs_stat"
        is ModemCommand.EfsList -> "efs_list"
        is ModemCommand.ApplyMaskSet -> "apply_mask_set"
        ModemCommand.RestoreMasks -> "restore_masks"
        is ModemCommand.EfsRead -> "efs_read"
        is ModemCommand.ServiceRead -> "service_read"
        is ModemCommand.StartCapture -> "start_capture"
        ModemCommand.StopCapture -> "stop_capture"
        is ModemCommand.PartitionBackup -> "partition_backup"
        ModemCommand.RemoteprocState -> "remoteproc_state"
        ModemCommand.SocketAudit -> "socket_audit"
        ModemCommand.Probe -> "probe"
    }
}

/**
 * The probe view of the [ModemCommandChannel] for one probe run.
 *
 * It refuses every command that [ReadOnlyProbeCommands] does not allow, without sending it. It
 * records the name of each sent command (at most [ProbeReport.MAX_COMMANDS], then it counts). It
 * bounds each call by its timeout also when the channel does not, and turns an exception from
 * the channel into [CommandOutcome.Failed]. It is safe to use from more than one coroutine.
 */
internal class ProbeChannel(private val channel: ModemCommandChannel) {
    private val lock = Any()
    private val sent = mutableListOf<String>()
    private var dropped = 0
    private var refused = 0

    /** The names of the sent commands, in order. */
    fun sentNames(): List<String> = synchronized(lock) { sent.toList() }

    /** The sent commands that did not fit in [sentNames]. */
    fun droppedCount(): Int = synchronized(lock) { dropped }

    /** The commands that this channel refused because they are not read-only. */
    fun refusedCount(): Int = synchronized(lock) { refused }

    /** Sends [command] when it is read-only and waits at most [timeout]. */
    suspend fun execute(command: ModemCommand, timeout: Duration): CommandOutcome {
        val name = ReadOnlyProbeCommands.nameOf(command)
        if (!ReadOnlyProbeCommands.isAllowed(command)) {
            synchronized(lock) { refused = refused.saturatingInc() }
            return CommandOutcome.Refused(RefuseReason.NOT_ALLOW_LISTED, "the probe sends read-only commands only")
        }
        if (!timeout.isPositive() || timeout.isInfinite()) return CommandOutcome.Timeout
        synchronized(lock) {
            if (sent.size < ProbeReport.MAX_COMMANDS) sent.add(name) else dropped = dropped.saturatingInc()
        }
        return try {
            withTimeoutOrNull(timeout) { channel.execute(command, timeout) } ?: CommandOutcome.Timeout
        } catch (e: TimeoutCancellationException) {
            // A timeout inside the channel. When the timeout of a caller fired, the caller is
            // cancelled and ensureActive throws, so the cancellation is not lost.
            currentCoroutineContext().ensureActive()
            CommandOutcome.Timeout
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            CommandOutcome.Failed(Evidence.errorName(e))
        }
    }
}

/** A short text for [outcome], for evidence. It never contains the payload. */
internal fun describeOutcome(outcome: CommandOutcome): String = when (outcome) {
    is CommandOutcome.Success -> "answered with ${outcome.payload.size} bytes"
    is CommandOutcome.Refused -> "refused (${outcome.reason.name.lowercase()})"
    CommandOutcome.Timeout -> "timed out"
    is CommandOutcome.Failed -> "failed (${Evidence.cleanOr(outcome.error, "no detail")})"
    CommandOutcome.Unsupported -> "not supported"
}

internal fun Int.saturatingInc(): Int = if (this == Int.MAX_VALUE) this else this + 1
