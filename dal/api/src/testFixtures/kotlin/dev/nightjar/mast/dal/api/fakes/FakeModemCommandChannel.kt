package dev.nightjar.mast.dal.api.fakes

import dev.nightjar.mast.dal.api.model.ChannelState
import dev.nightjar.mast.dal.api.model.CommandOutcome
import dev.nightjar.mast.dal.api.model.MaskSet
import dev.nightjar.mast.dal.api.plugin.PluginMeta
import dev.nightjar.mast.dal.api.plugin.RefuseReason
import dev.nightjar.mast.dal.api.provider.ModemCommand
import dev.nightjar.mast.dal.api.provider.ModemCommandChannel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlin.time.Duration

/**
 * An in-memory [ModemCommandChannel] with a response table keyed by command.
 *
 * [execute] answers in this order:
 * 1. A timeout that is not positive gives [CommandOutcome.Timeout] at once. A timeout that is not
 *    finite is a programming error, because the channel never waits without a limit.
 * 2. A [state] other than [ChannelState.READY] or [ChannelState.DEGRADED] gives
 *    [RefuseReason.NOT_AVAILABLE].
 * 3. An injected fault gives its result. [FakeFault.Hang] waits for the full timeout and then gives
 *    [CommandOutcome.Timeout].
 * 4. A modem file command outside [efsAllowList], or a service read outside [serviceReadAllowList],
 *    gives [RefuseReason.NOT_ALLOW_LISTED]. A null list allows all.
 * 5. The scripted response for the command. A response with a latency of the timeout or more waits
 *    for the timeout and gives [CommandOutcome.Timeout].
 * 6. [defaultOutcome] for a command without a scripted response.
 *
 * The fake tracks the active mask set and the capture state from successful commands. Waits use
 * coroutine time, so tests under `runTest` stay deterministic. A scripted success payload is copied
 * when it is scripted and when it is returned.
 *
 * @param efsAllowList The canonical modem file paths that file commands may name, with all paths
 *   below them.
 * @param serviceReadAllowList The (service, message) pairs that a service read may name.
 * @param defaultOutcome The initial value of [defaultOutcome].
 * @param clockMs The time source for the end of a capture window, in milliseconds.
 */
public class FakeModemCommandChannel(
    initialState: ChannelState = ChannelState.READY,
    public val efsAllowList: Set<String>? = null,
    public val serviceReadAllowList: Set<Pair<Int, Int>>? = null,
    defaultOutcome: CommandOutcome = CommandOutcome.Unsupported,
    private val clockMs: () -> Long = { 0L },
    override val meta: PluginMeta = fakeMeta("fake_modem_command_channel"),
) : ModemCommandChannel {
    private val lock = Any()
    private val mutableState = MutableStateFlow(initialState)
    private val responses = mutableMapOf<ModemCommand, Scripted>()
    private var maskSet: MaskSet? = null
    private var captureEndMs: Long? = null

    /** The outcome of a command without a scripted response. */
    @Volatile public var defaultOutcome: CommandOutcome = defaultOutcome

    /** The calls on this fake. */
    public val callLog: FakeCallLog = FakeCallLog()

    /** The injected faults. The only method is `execute`. */
    public val faults: FakeFaults = FakeFaults(METHODS)

    init {
        efsAllowList?.forEach { require(isCanonicalPath(it)) { "Not a canonical path: $it" } }
    }

    override val state: StateFlow<ChannelState> = mutableState.asStateFlow()

    /** The mask set that the last successful [ModemCommand.ApplyMaskSet] applied, or null after a restore. */
    public val activeMaskSet: MaskSet?
        get() = synchronized(lock) { maskSet }

    /**
     * True after a successful [ModemCommand.StartCapture] until a successful
     * [ModemCommand.StopCapture] or the end of the capture window on [clockMs].
     */
    public val captureRunning: Boolean
        get() = synchronized(lock) { captureEndMs?.let { clockMs() < it } ?: false }

    /** The commands in call order. */
    public fun commands(): List<ModemCommand> = callLog.callsTo("execute").map { it.args.first() as ModemCommand }

    /**
     * Sets the connection state. A move to [ChannelState.DISCONNECTED] or [ChannelState.CONNECTING]
     * clears the active mask set and stops the capture, because the modem loses both when the
     * connection drops.
     */
    public fun setState(state: ChannelState) {
        if (state == ChannelState.DISCONNECTED || state == ChannelState.CONNECTING) {
            synchronized(lock) {
                maskSet = null
                captureEndMs = null
            }
        }
        mutableState.value = state
    }

    /**
     * Simulates a modem restart: the state moves DISCONNECTED, CONNECTING, then READY. The mask set
     * and the capture are cleared, so the caller must apply its mask set again.
     */
    public fun modemRestart() {
        setState(ChannelState.DISCONNECTED)
        setState(ChannelState.CONNECTING)
        setState(ChannelState.READY)
    }

    /**
     * Scripts the [outcome] of [command]. A later call for the same command replaces it.
     *
     * @param latency The time the reply takes. It must not be negative.
     */
    public fun respond(command: ModemCommand, outcome: CommandOutcome, latency: Duration = Duration.ZERO) {
        require(!latency.isNegative()) { "latency must not be negative: $latency" }
        // A copy of the key keeps the table valid when the caller later changes its byte array.
        val key = if (command is ModemCommand.ServiceRead) command.copy(tlvs = command.tlvs.copyOf()) else command
        synchronized(lock) { responses[key] = Scripted(outcome.copied(), latency) }
    }

    /** Removes all scripted responses. */
    public fun clearResponses() {
        synchronized(lock) { responses.clear() }
    }

    override suspend fun execute(command: ModemCommand, timeout: Duration): CommandOutcome {
        callLog.record("execute", command, timeout)
        require(timeout.isFinite()) { "The channel never waits without a limit: timeout $timeout" }
        if (!timeout.isPositive()) return CommandOutcome.Timeout
        if (state.value != ChannelState.READY && state.value != ChannelState.DEGRADED) {
            return CommandOutcome.Refused(RefuseReason.NOT_AVAILABLE, "the channel is ${state.value}")
        }
        faults.take("execute")?.let { fault ->
            if (fault == FakeFault.Hang) delay(timeout)
            return fault.toCommandOutcome()
        }
        refusal(command)?.let { return it }
        val scripted = synchronized(lock) { responses[command] } ?: Scripted(defaultOutcome, Duration.ZERO)
        if (scripted.latency >= timeout) {
            delay(timeout)
            return CommandOutcome.Timeout
        }
        if (scripted.latency.isPositive()) delay(scripted.latency)
        val outcome = scripted.outcome.copied()
        if (outcome is CommandOutcome.Success) track(command)
        return outcome
    }

    private fun refusal(command: ModemCommand): CommandOutcome? {
        val path = when (command) {
            is ModemCommand.EfsStat -> command.path
            is ModemCommand.EfsRead -> command.path
            is ModemCommand.EfsList -> command.dir
            else -> null
        }
        val efsList = efsAllowList
        if (path != null && efsList != null && (!isCanonicalPath(path) || efsList.none { isAtOrBelow(path, it) })) {
            return CommandOutcome.Refused(RefuseReason.NOT_ALLOW_LISTED, "the modem file path is not on the allow-list")
        }
        val serviceList = serviceReadAllowList
        if (command is ModemCommand.ServiceRead && serviceList != null &&
            (command.service to command.msgId) !in serviceList
        ) {
            return CommandOutcome.Refused(RefuseReason.NOT_ALLOW_LISTED, "the service read is not on the allow-list")
        }
        return null
    }

    private fun track(command: ModemCommand) {
        synchronized(lock) {
            when (command) {
                is ModemCommand.ApplyMaskSet -> maskSet = command.name

                ModemCommand.RestoreMasks -> maskSet = null

                is ModemCommand.StartCapture ->
                    captureEndMs =
                        clockMs().saturatingPlus(command.window.coerceAtLeast(Duration.ZERO).inWholeMilliseconds)

                ModemCommand.StopCapture -> captureEndMs = null

                else -> Unit
            }
        }
    }

    private fun CommandOutcome.copied(): CommandOutcome =
        if (this is CommandOutcome.Success) CommandOutcome.Success(payload.copyOf()) else this

    private class Scripted(val outcome: CommandOutcome, val latency: Duration)

    public companion object {
        /** The method names that accept faults. */
        public val METHODS: Set<String> = setOf("execute")
    }
}
