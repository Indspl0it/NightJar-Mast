package dev.nightjar.mast.app.wiring.probe

import dev.nightjar.mast.backend.bridgeclient.command.BridgeCommands
import dev.nightjar.mast.backend.bridgeclient.health.BridgeAvailability
import dev.nightjar.mast.backend.bridgeclient.health.BridgeAvailabilityState
import dev.nightjar.mast.backend.bridgeclient.health.RootCheck
import dev.nightjar.mast.backend.bridgeclient.ipc.BridgeHealth
import dev.nightjar.mast.backend.bridgeclient.ipc.BridgeState
import dev.nightjar.mast.dal.api.model.ChannelState
import dev.nightjar.mast.dal.api.model.CommandOutcome
import dev.nightjar.mast.dal.api.model.MaskSet
import dev.nightjar.mast.dal.api.model.ModemRunState
import dev.nightjar.mast.dal.api.model.QdbStatus
import dev.nightjar.mast.dal.api.plugin.CORE_API_LEVEL
import dev.nightjar.mast.dal.api.plugin.PluginMeta
import dev.nightjar.mast.dal.api.provider.ModemCommand
import dev.nightjar.mast.dal.api.provider.ModemCommandChannel
import dev.nightjar.mast.dal.api.provider.ModemInfoProvider
import dev.nightjar.mast.dal.registry.probe.checks.HookHeartbeat
import dev.nightjar.mast.dal.registry.qdb.F3MapMatch
import dev.nightjar.mast.dal.registry.probe.checks.OtaLogFrame
import dev.nightjar.mast.dal.registry.probe.checks.ProbeSources
import dev.nightjar.mast.dal.registry.probe.checks.RadioInterfaceInfo
import dev.nightjar.mast.dal.registry.probe.tier.ProbeRecordStore
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.withContext
import nightjar.contract.v1.MaskSet as BridgeMaskSet
import nightjar.contract.v1.ModemBuildInfo
import java.io.File
import java.io.IOException
import kotlin.time.Duration

/**
 * The modem commands over the bridge: version, build ID, QMI reads on the bridge read list, EFS2
 * reads, modem processor state, socket audit and the bridge probe, and the commands of
 * the mask, capture and backup controls (see [maskFor], [captureMaskSet] and [backup]). A mask set
 * name that has no bridge mask set gives [CommandOutcome.Unsupported].
 */
class BridgeModemCommandChannel(
    private val commands: BridgeCommands,
    health: StateFlow<BridgeHealth>,
    scope: CoroutineScope,
) : ModemCommandChannel {
    override val meta: PluginMeta = meta("bridge_command_channel")

    override val state: StateFlow<ChannelState> =
        health.map { channelState(it) }.stateIn(scope, SharingStarted.Eagerly, channelState(health.value))

    override suspend fun execute(command: ModemCommand, timeout: Duration): CommandOutcome {
        val ms = timeout.inWholeMilliseconds.coerceAtLeast(0L)
        return when (command) {
            ModemCommand.Verno -> commands.verno(ms)
            ModemCommand.ExtBuildId -> commands.extBuildId(ms)
            is ModemCommand.ServiceRead -> commands.qmiRequest(command.service, command.msgId, command.tlvs, ms)
            is ModemCommand.EfsStat -> commands.efsStat(command.path, ms)
            is ModemCommand.EfsRead -> commands.efsRead(command.path, timeoutMs = ms)
            is ModemCommand.EfsList -> commands.efsList(command.dir, ms)
            ModemCommand.RemoteprocState -> commands.remoteprocState(ms)
            ModemCommand.SocketAudit -> commands.socketAudit(ms)
            ModemCommand.Probe -> commands.probe(ms)
            is ModemCommand.ApplyMaskSet ->
                maskFor(command.name)?.let { commands.applyMask(it, timeoutMs = ms) } ?: CommandOutcome.Unsupported
            ModemCommand.RestoreMasks -> commands.restoreMask(ms)
            is ModemCommand.StartCapture -> commands.startCapture(
                maskSet = captureMaskSet,
                timeoutMs = ms,
            )
            ModemCommand.StopCapture -> commands.stopCapture(ms)
            is ModemCommand.PartitionBackup -> backup(command, ms)
        }
    }

    /**
     * Starts the bridge backup. The bridge copies to its own backup folder, so [ModemCommand.PartitionBackup.destDir]
     * is not used. No partition starts the whole backup list; each named partition must be on that list. The
     * first command that does not succeed ends the run and is the answer.
     */
    private suspend fun backup(command: ModemCommand.PartitionBackup, timeoutMs: Long): CommandOutcome {
        if (command.partitions.isEmpty()) return commands.startBackup(timeoutMs)
        var last: CommandOutcome = CommandOutcome.Unsupported
        for (partition in command.partitions) {
            last = commands.partitionBackup(partition, timeoutMs)
            if (last !is CommandOutcome.Success) return last
        }
        return last
    }

    companion object {
        /** The bridge mask set of a capture window: the full set that a user-started capture needs. */
        val captureMaskSet: BridgeMaskSet = BridgeMaskSet.MASK_SET_RESEARCH

        /**
         * The bridge mask set for [name]: baseline is the minimal set, extended the standard set,
         * capture the research set. The bridge names (`minimal`, `standard`, `research`) pass through.
         * Any other name has no bridge mask set: null.
         */
        fun maskFor(name: MaskSet): BridgeMaskSet? = when (name.name) {
            MaskSet.BASELINE.name, "minimal" -> BridgeMaskSet.MASK_SET_MINIMAL
            MaskSet.EXTENDED.name, "standard" -> BridgeMaskSet.MASK_SET_STANDARD
            MaskSet.CAPTURE.name, "research" -> BridgeMaskSet.MASK_SET_RESEARCH
            else -> null
        }

        fun channelState(health: BridgeHealth): ChannelState = when (health.state) {
            BridgeState.UP -> ChannelState.READY
            BridgeState.CONNECTING -> ChannelState.CONNECTING
            else -> ChannelState.DISCONNECTED
        }
    }
}

/**
 * The modem facts of the probe: the build from the bridge version and build ID commands, the run
 * state from the modem processor state in the bridge health.
 *
 * - The QMI database status comes from the F3 maps of the profiles: a map whose build prefix fits
 *   the running build ID is a match; maps that all name other builds are a mismatch; no build ID or
 *   no map at all is missing.
 *
 * @param f3Maps The F3 maps of the profiles.
 */
class BridgeModemInfo(
    private val commands: BridgeCommands,
    private val health: StateFlow<BridgeHealth>,
    scope: CoroutineScope,
    private val f3Maps: suspend () -> List<F3MapMatch> = { emptyList() },
) : ModemInfoProvider {
    override val meta: PluginMeta = meta("bridge_modem_info")

    override val modemState: StateFlow<ModemRunState> =
        health.map { runState(it) }.stateIn(scope, SharingStarted.Eagerly, runState(health.value))

    override suspend fun buildInfo(): ModemBuildInfo {
        val build = text(commands.extBuildId(TIMEOUT_MS))?.trim().orEmpty()
        val baseband = text(commands.verno(TIMEOUT_MS))?.let(::versionDirectory).orEmpty()
        return ModemBuildInfo(ext_build_id = build, baseband_version = baseband)
    }

    override suspend fun qdbStatus(): QdbStatus {
        val build = text(commands.extBuildId(TIMEOUT_MS))?.trim().orEmpty()
        val maps = try {
            f3Maps()
        } catch (e: CancellationException) {
            throw e
        } catch (@Suppress("TooGenericExceptionCaught") e: Exception) {
            emptyList()
        }
        return qdbStatusOf(build, maps)
    }

    companion object {
        private const val TIMEOUT_MS: Long = 2_000L

        /** The database status of [buildId] against the F3 [maps] of the profiles. */
        fun qdbStatusOf(buildId: String, maps: List<F3MapMatch>): QdbStatus = when {
            buildId.isEmpty() || maps.isEmpty() -> QdbStatus.MISSING
            maps.any { buildId.startsWith(it.buildPrefix) } -> QdbStatus.MATCHED
            else -> QdbStatus.MISMATCHED
        }
        private const val VERNO_FIELDS: Int = 5

        fun runState(health: BridgeHealth): ModemRunState {
            val state = health.status?.remoteproc_state?.trim()?.lowercase().orEmpty()
            return when {
                health.state != BridgeState.UP || state.isEmpty() -> ModemRunState.UNKNOWN
                state == "running" -> ModemRunState.RUNNING
                state == "crashed" -> ModemRunState.CRASHED
                state == "offline" -> ModemRunState.OFFLINE
                else -> ModemRunState.UNKNOWN
            }
        }

        /** The version directory, the last of the five `\n`-separated fields of the version reply. */
        fun versionDirectory(verno: String): String? {
            val fields = verno.split('\n')
            return if (fields.size >= VERNO_FIELDS) fields[VERNO_FIELDS - 1].trim().takeIf { it.isNotEmpty() } else null
        }

        private fun text(outcome: CommandOutcome): String? =
            (outcome as? CommandOutcome.Success)?.payload?.toString(Charsets.UTF_8)
    }
}

/**
 * The phone facts of the probe. Root and bridge reachability come from the bridge availability,
 * system properties from the framework. The radio interface, the OEM hook, the boot module and
 * the over-the-air log frames are not known here: null and no frames, so those checks report
 * "not known" and never "works".
 */
class AppProbeSources(private val availability: StateFlow<BridgeAvailability>) : ProbeSources {
    override suspend fun rootGranted(): Boolean? = when (availability.value.rootCheck) {
        RootCheck.GRANTED -> true
        RootCheck.DENIED, RootCheck.ABSENT -> false
        else -> null
    }

    override suspend fun systemProperty(name: String): String? = withContext(Dispatchers.IO) {
        try {
            val get = Class.forName("android.os.SystemProperties").getMethod("get", String::class.java)
            (get.invoke(null, name) as? String)?.takeIf { it.isNotEmpty() }
        } catch (e: ReflectiveOperationException) {
            null
        } catch (e: RuntimeException) {
            null
        }
    }

    override suspend fun qrtrServices(): Set<Long>? = null

    override fun otaLogFrames(): Flow<OtaLogFrame> = emptyFlow()

    override suspend fun radioInterface(): RadioInterfaceInfo? = null

    override suspend fun oemHookLoaded(): Boolean? = null

    override suspend fun oemKeyLogHandlerResolved(): Boolean? = null

    override suspend fun guardedWriterReachable(): Boolean? = when (availability.value.state) {
        BridgeAvailabilityState.UP, BridgeAvailabilityState.NO_DIAG -> true
        BridgeAvailabilityState.UNKNOWN, BridgeAvailabilityState.CONNECTING -> null
        else -> false
    }

    override suspend fun moduleServicePresent(): Boolean? = null

    override suspend fun hookHeartbeat(): HookHeartbeat? = null
}

/** The probe record in one file. A missing or unreadable file reads as no record. */
class FileProbeRecordStore(private val file: File) : ProbeRecordStore {
    override suspend fun read(): String? = withContext(Dispatchers.IO) {
        try {
            if (file.isFile && file.length() <= MAX_BYTES) file.readText() else null
        } catch (e: IOException) {
            null
        }
    }

    override suspend fun write(text: String): Unit = withContext(Dispatchers.IO) {
        val temp = File(file.parentFile, file.name + ".tmp")
        temp.writeText(text)
        if (!temp.renameTo(file)) {
            file.writeText(text)
            temp.delete()
        }
    }

    private companion object {
        const val MAX_BYTES: Long = 1_048_576L
    }
}

private fun meta(id: String): PluginMeta = PluginMeta(
    id = id,
    version = 1,
    apiLevels = CORE_API_LEVEL..CORE_API_LEVEL,
    requires = emptySet(),
    provides = emptySet(),
)
