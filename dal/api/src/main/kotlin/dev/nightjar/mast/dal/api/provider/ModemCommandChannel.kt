package dev.nightjar.mast.dal.api.provider

import dev.nightjar.mast.dal.api.model.ChannelState
import dev.nightjar.mast.dal.api.model.CommandOutcome
import dev.nightjar.mast.dal.api.plugin.Plugin
import kotlinx.coroutines.flow.StateFlow
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/**
 * A channel for modem commands that only read data or change logging. No command changes the
 * radio, the modem settings or the network state. Those changes go through [NvStore],
 * [RadioPolicyProvider] and [LocationControlProvider], which take a journal transaction.
 *
 * It serves the modem build check, the modem file read, the log mask control, the capture window,
 * the partition backup and the modem client audit.
 *
 * @since apiLevel 1
 */
public interface ModemCommandChannel : Plugin {
    /** The connection state of the channel, for the Health screen and command gating. */
    public val state: StateFlow<ChannelState>

    /**
     * Runs one command and waits at most [timeout] for the reply. A command that does not reply
     * in time returns [CommandOutcome.Timeout]. The channel never blocks without a time limit.
     */
    public suspend fun execute(command: ModemCommand, timeout: Duration = 5.seconds): CommandOutcome
}
