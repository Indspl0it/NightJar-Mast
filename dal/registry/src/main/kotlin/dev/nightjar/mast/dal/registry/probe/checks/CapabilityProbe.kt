package dev.nightjar.mast.dal.registry.probe.checks

import dev.nightjar.mast.dal.api.model.CommandOutcome
import dev.nightjar.mast.dal.api.model.NvStat
import dev.nightjar.mast.dal.api.model.QdbStatus
import dev.nightjar.mast.dal.api.model.SimInfo
import dev.nightjar.mast.dal.api.plugin.RefuseReason
import dev.nightjar.mast.dal.api.provider.ModemCommand
import dev.nightjar.mast.dal.api.provider.ModemCommandChannel
import dev.nightjar.mast.dal.api.provider.ModemInfoProvider
import dev.nightjar.mast.dal.api.provider.NvStore
import dev.nightjar.mast.dal.api.provider.SimProvider
import dev.nightjar.mast.dal.registry.chipset.ChipsetCatalog
import dev.nightjar.mast.dal.registry.profile.DeviceProfile
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.coroutines.cancellation.CancellationException
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource

/**
 * The time limits of one probe run.
 *
 * The checks run in parallel. The longest chain is the DIAG version request followed by the
 * over-the-air log check (mask set, listen window, mask restore). [total] must cover that chain
 * and every other check, so the probe always ends within [total].
 *
 * @property checkTimeout The limit for each check other than the DIAG chain.
 * @property commandTimeout The limit for each modem command.
 * @property otaListenWindow How long the over-the-air log check listens.
 * @property total The limit for the whole probe.
 * @property hookHeartbeatMaxAge The oldest hook heartbeat that still counts as alive.
 * @property maxEfsStatPaths The most profile paths that the modem file read check tries.
 */
data class ProbeTiming(
    val checkTimeout: Duration = 3.seconds,
    val commandTimeout: Duration = 2.seconds,
    val otaListenWindow: Duration = 10.seconds,
    val total: Duration = 20.seconds,
    val hookHeartbeatMaxAge: Duration = 5.minutes,
    val maxEfsStatPaths: Int = 3,
) {
    init {
        for ((name, value) in listOf(
            "checkTimeout" to checkTimeout,
            "commandTimeout" to commandTimeout,
            "otaListenWindow" to otaListenWindow,
            "total" to total,
            "hookHeartbeatMaxAge" to hookHeartbeatMaxAge,
        )) {
            require(value.isPositive() && value.isFinite()) { "$name must be positive and finite: $value" }
        }
        require(maxEfsStatPaths in 1..MAX_EFS_STAT_PATHS) { "maxEfsStatPaths must be 1 to $MAX_EFS_STAT_PATHS" }
        require(checkTimeout <= total) { "checkTimeout must not be longer than total" }
        require(diagChain <= total) { "The DIAG chain ($diagChain) must fit in total ($total)" }
    }

    /**
     * The longest time of the DIAG chain: version request, mask set, listen window, mask restore,
     * and [SLACK] for each of its two steps.
     */
    val diagChain: Duration
        get() = commandTimeout * 3 + otaListenWindow + SLACK * 2

    companion object {
        /**
         * The extra time that a step bound adds to the sum of its inner bounds, so that the step
         * bound does not fire at the same moment as the last inner bound.
         */
        val SLACK: Duration = 500.milliseconds

        /** The most profile paths that the modem file read check may try. */
        const val MAX_EFS_STAT_PATHS: Int = 16
    }
}

/**
 * The capability probe checks. It runs every check, records each result with evidence and builds
 * the [ProbeReport]. It never changes modem state: it sends only read-only modem commands (see
 * [ReadOnlyProbeCommands]), never calls [NvStore.write] or [NvStore.delete], and only reads from
 * [sources]. Every check is bounded in time. A check that fails, times out or gets no answer is
 * [CheckStatus.UNKNOWN], never [CheckStatus.SUPPORTED].
 *
 * Only one run happens at a time. A second call waits for the first.
 *
 * @param chipsets The chipset families: which makers have a modem backend and which QRTR services their modems list.
 * @param clockMs The wall clock for [ProbeReport.startedAtMs].
 * @param timeSource The monotonic time source for durations.
 */
class CapabilityProbe(
    private val sources: ProbeSources,
    private val channel: ModemCommandChannel,
    private val modemInfo: ModemInfoProvider,
    private val nvStore: NvStore,
    private val simProvider: SimProvider,
    private val chipsets: ChipsetCatalog,
    val timing: ProbeTiming = ProbeTiming(),
    private val clockMs: () -> Long = System::currentTimeMillis,
    private val timeSource: TimeSource = TimeSource.Monotonic,
) {
    private val runMutex = Mutex()
    private val otaCheck = OtaLogModeCheck(channel, sources, timing.otaListenWindow, timing.commandTimeout)

    /**
     * Runs every check against the phone, with [profile] as the matched device profile (null when
     * no profile matched), and returns the report.
     */
    suspend fun run(profile: DeviceProfile?): ProbeReport = runMutex.withLock {
        val startedAtMs = clockMs()
        val start = timeSource.markNow()
        val probeChannel = ProbeChannel(channel)
        val t = timing.checkTimeout
        val parts = coroutineScope {
            val root = async { bounded(ProbeCheck.ROOT, t) { checkRoot() } }
            val chipset = async { bounded(ProbeCheck.CHIPSET, t) { checkChipset() } }
            val qrtr = async { bounded(ProbeCheck.QRTR_SERVICES, t) { checkQrtr(profile) } }
            val diagChain = async { diagAndOtaChain(probeChannel) }
            val build = async { bounded(ProbeCheck.EXT_BUILD_ID, t) { checkExtBuildId() } }
            val qdb = async { bounded(ProbeCheck.QDB, t) { checkQdb() } }
            val radio = async { bounded(ProbeCheck.RADIO_INTERFACE, t) { checkRadioInterface() } }
            val oem = async { bounded(ProbeCheck.OEM_EXTENSION, t) { checkOemExtension(profile) } }
            val efsRead = async { bounded(ProbeCheck.EFS_READ, t) { checkEfsRead(profile) } }
            val efsWrite = async { bounded(ProbeCheck.EFS_WRITE_READY, t) { checkEfsWriteReady(profile) } }
            val sim = async { bounded(ProbeCheck.SIM_COUNT, t) { checkSimCount() } }
            val l2 = async { bounded(ProbeCheck.INSTALL_L2, t) { checkModuleService() } }
            val l3 = async { bounded(ProbeCheck.INSTALL_L3, t) { checkHookHeartbeat() } }
            val (diag, ota) = diagChain.await()
            Parts(
                root.await(), chipset.await(), qrtr.await(), diag, build.await(), ota, qdb.await(),
                radio.await(), oem.await(), efsRead.await(), efsWrite.await(), sim.await(), l2.await(), l3.await(),
            )
        }
        val checks = listOf(
            parts.root.result, parts.chipset.result, parts.qrtr.result, parts.diag.result, parts.build.result,
            parts.ota.result, parts.qdb.result, parts.radio.result, parts.oem.result, parts.efsRead.result,
            parts.efsWrite.result, parts.sim.result, parts.l2.result, parts.l3.result,
        )
        val facts = ProbeFacts(
            profileId = Evidence.clean(profile?.profile),
            socManufacturer = parts.chipset.value?.first,
            boardPlatform = parts.chipset.value?.second,
            qrtrFound = parts.qrtr.value?.found.orEmpty(),
            qrtrMissing = parts.qrtr.value?.missing.orEmpty(),
            extBuildId = parts.build.value,
            otaLogMode = parts.ota.value ?: OtaLogMode.UNKNOWN,
            qdbStatus = parts.qdb.value,
            radioInterfaceVersion = parts.radio.value?.version,
            radioApis = parts.radio.value?.apis.orEmpty(),
            simSlots = parts.sim.value?.first,
            simPresent = parts.sim.value?.second,
        )
        ProbeReport(
            startedAtMs = startedAtMs,
            durationMs = start.elapsedNow().inWholeMilliseconds.coerceAtLeast(0),
            checks = checks,
            facts = facts,
            limits = ProbeLimit.from(checks),
            commandsSent = probeChannel.sentNames(),
            commandsDropped = probeChannel.droppedCount(),
            commandsRefused = probeChannel.refusedCount(),
        )
    }

    /**
     * Checks the over-the-air log mode again at each element of [triggers], until it is known or
     * six checks ran. The first check runs at once. Call it after a run whose mode is
     * [OtaLogMode.UNKNOWN]. [onAttempt] gets each result.
     */
    suspend fun recheckOtaLogMode(
        triggers: Flow<Unit> = emptyFlow(),
        onAttempt: (OtaLogResult) -> Unit = {},
    ): OtaLogResult = otaCheck.recheckUntilKnown(triggers, onAttempt = onAttempt)

    private suspend fun diagAndOtaChain(probeChannel: ProbeChannel): Pair<Checked<Unit>, Checked<OtaLogMode>> {
        val diag = bounded(ProbeCheck.DIAG, timing.commandTimeout + ProbeTiming.SLACK) { checkDiag(probeChannel) }
        if (diag.result.status != CheckStatus.SUPPORTED) {
            val skipped = Checked<OtaLogMode>(
                CheckResult(ProbeCheck.OTA_LOG_MODE, CheckStatus.UNKNOWN, "not checked: DIAG not confirmed", 0),
                OtaLogMode.UNKNOWN,
            )
            return diag to skipped
        }
        val ota = bounded(ProbeCheck.OTA_LOG_MODE, otaCheck.maxDuration + ProbeTiming.SLACK) {
            val result = otaCheck.run(probeChannel)
            val status = when (result.mode) {
                OtaLogMode.PLAINTEXT -> CheckStatus.SUPPORTED
                OtaLogMode.ENCRYPTED -> CheckStatus.NOT_SUPPORTED
                OtaLogMode.UNKNOWN -> CheckStatus.UNKNOWN
            }
            Outcome(status, result.evidence, result.mode)
        }
        return diag to ota
    }

    private suspend fun checkRoot(): Outcome<Unit> = when (sources.rootGranted()) {
        true -> Outcome(CheckStatus.SUPPORTED, "root granted")
        false -> Outcome(CheckStatus.NOT_SUPPORTED, "root refused")
        null -> Outcome(CheckStatus.UNKNOWN, "root answer not known")
    }

    private suspend fun checkChipset(): Outcome<Pair<String?, String?>> {
        val maker = Evidence.clean(sources.systemProperty(PROP_SOC_MANUFACTURER))
        val platform = Evidence.clean(sources.systemProperty(PROP_BOARD_PLATFORM))
        val value = maker to platform
        val evidence = "$PROP_SOC_MANUFACTURER=${maker ?: "unset"}, $PROP_BOARD_PLATFORM=${platform ?: "unset"}"
        val status = when {
            maker == null -> CheckStatus.UNKNOWN
            chipsets.byMaker(maker)?.hasModemBackend == true -> CheckStatus.SUPPORTED
            else -> CheckStatus.NOT_SUPPORTED
        }
        return Outcome(status, evidence, value)
    }

    private suspend fun checkQrtr(profile: DeviceProfile?): Outcome<QrtrResult> {
        val profileServices = profile?.qrtrServices?.values.orEmpty().filter { it in 0..MAX_U32 }
        // The core services come from the chipset family. When the maker is not known, every family
        // with a modem backend adds its core services, so a missing property does not hide a modem.
        val maker = Evidence.clean(sources.systemProperty(PROP_SOC_MANUFACTURER))
        val coreServices = chipsets.byMaker(maker)?.coreQrtrServices ?: chipsets.supportedCoreServices
        val expected = (coreServices + profileServices).toSortedSet().take(ProbeFacts.MAX_QRTR_SERVICES)
        val listed = sources.qrtrServices()
            ?: return Outcome(CheckStatus.UNKNOWN, "service lookup gave no answer")
        val found = expected.filter { it in listed }
        val missing = expected.filter { it !in listed }
        val coreFound = coreServices.count { it in listed }
        val status = when {
            missing.isEmpty() -> CheckStatus.SUPPORTED
            found.isEmpty() -> CheckStatus.NOT_SUPPORTED
            else -> CheckStatus.PARTIAL
        }
        val evidence = "core $coreFound of ${coreServices.size}, expected ${found.size} of ${expected.size}, " +
            "missing ${if (missing.isEmpty()) "none" else missing.joinToString(" ")}"
        return Outcome(status, evidence, QrtrResult(found, missing))
    }

    private suspend fun checkDiag(probeChannel: ProbeChannel): Outcome<Unit> {
        val outcome = probeChannel.execute(ModemCommand.Verno, timing.commandTimeout)
        val status = when (outcome) {
            is CommandOutcome.Success ->
                if (outcome.payload.isNotEmpty()) CheckStatus.SUPPORTED else CheckStatus.UNKNOWN

            CommandOutcome.Unsupported -> CheckStatus.NOT_SUPPORTED

            // Not available means the channel is down now: that says nothing about DIAG itself.
            is CommandOutcome.Refused ->
                if (outcome.reason == RefuseReason.NOT_AVAILABLE) CheckStatus.UNKNOWN else CheckStatus.NOT_SUPPORTED

            CommandOutcome.Timeout, is CommandOutcome.Failed -> CheckStatus.UNKNOWN
        }
        return Outcome(status, "version request ${describeOutcome(outcome)}")
    }

    private suspend fun checkExtBuildId(): Outcome<String> {
        val id = Evidence.clean(modemInfo.buildInfo().ext_build_id)
            ?: return Outcome(CheckStatus.UNKNOWN, "extended build identifier is empty")
        return Outcome(CheckStatus.SUPPORTED, "extended build identifier read", id)
    }

    private suspend fun checkQdb(): Outcome<QdbStatus> {
        val qdb = modemInfo.qdbStatus()
        val status = when (qdb) {
            QdbStatus.MATCHED -> CheckStatus.SUPPORTED
            QdbStatus.EXTRACTABLE -> CheckStatus.PARTIAL
            QdbStatus.MISMATCHED, QdbStatus.MISSING -> CheckStatus.NOT_SUPPORTED
        }
        return Outcome(status, "database ${qdb.name.lowercase()}", qdb)
    }

    private suspend fun checkRadioInterface(): Outcome<RadioResult> {
        val info = sources.radioInterface()
            ?: return Outcome(CheckStatus.UNKNOWN, "radio interface gave no answer")
        val version = Evidence.clean(info.version)
        val apis = sortedMapOf<String, ApiResult>()
        var dropped = 0
        for ((name, result) in info.apis) {
            if (Evidence.isValidApiName(name) && apis.size < ProbeFacts.MAX_RADIO_APIS) {
                apis[name] = result
            } else {
                dropped++
            }
        }
        val works = apis.values.count { it == ApiResult.WORKS }
        val status = when {
            apis.isEmpty() -> CheckStatus.UNKNOWN
            works == apis.size -> CheckStatus.SUPPORTED
            works > 0 -> CheckStatus.PARTIAL
            apis.values.all { it == ApiResult.NOT_SUPPORTED } -> CheckStatus.NOT_SUPPORTED
            else -> CheckStatus.UNKNOWN
        }
        val evidence = "version ${version ?: "unknown"}, $works of ${apis.size} security APIs work" +
            if (dropped > 0) ", $dropped entries dropped" else ""
        return Outcome(status, evidence, RadioResult(version, apis))
    }

    private suspend fun checkOemExtension(profile: DeviceProfile?): Outcome<Unit> {
        val named = if (profile == null) "no profile" else "profile extension ${profile.oemExtension ?: "none"}"
        val hook = sources.oemHookLoaded()
        val handler = if (hook == true) sources.oemKeyLogHandlerResolved() else null
        val status = when {
            hook == null -> CheckStatus.UNKNOWN
            !hook -> CheckStatus.NOT_SUPPORTED
            handler == true -> CheckStatus.SUPPORTED
            else -> CheckStatus.PARTIAL
        }
        val handlerText = when (handler) {
            true -> "resolved"
            false -> "not resolved"
            null -> "not known"
        }
        val hookText = when (hook) {
            true -> "hook loaded, key log handler $handlerText"
            false -> "hook not loaded"
            null -> "hook answer not known"
        }
        return Outcome(status, "$named, $hookText")
    }

    private suspend fun checkEfsRead(profile: DeviceProfile?): Outcome<Unit> {
        val paths = profile?.nvAllowList.orEmpty().map { it.path }.distinct().sorted().take(timing.maxEfsStatPaths)
        if (paths.isEmpty()) return Outcome(CheckStatus.UNKNOWN, "no profile path to read")
        // One share is left free, so that the check bound never fires at the same moment.
        val perPath = timing.checkTimeout / (paths.size + 1)
        var answered = 0
        var absent = 0
        var failed = 0
        for (path in paths) {
            val stat = try {
                withTimeoutOrNull(perPath) { StatAnswer(nvStore.stat(path)) }
            } catch (e: TimeoutCancellationException) {
                currentCoroutineContext().ensureActive()
                null
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                null
            }
            when {
                stat == null -> failed++

                stat.value == null -> absent++

                else -> {
                    answered++
                    break
                }
            }
        }
        // The paths never go in the evidence: only counts.
        val evidence = "metadata read: $answered answered, $absent absent, $failed failed of ${paths.size} tried"
        val status = if (answered > 0) CheckStatus.SUPPORTED else CheckStatus.UNKNOWN
        return Outcome(status, evidence)
    }

    private suspend fun checkEfsWriteReady(profile: DeviceProfile?): Outcome<Unit> {
        // No write is sent. Readiness is the writer answer plus a non-empty allow-list.
        if (profile == null) return Outcome(CheckStatus.NOT_SUPPORTED, "no matched profile, so no allow-list")
        val reachable = sources.guardedWriterReachable()
            ?: return Outcome(CheckStatus.UNKNOWN, "guarded writer answer not known")
        if (!reachable) return Outcome(CheckStatus.NOT_SUPPORTED, "guarded writer does not answer")
        val writable = nvStore.allowList().count { it.writable }
        return if (writable > 0) {
            Outcome(CheckStatus.SUPPORTED, "guarded writer answers, $writable writable allow-list entries")
        } else {
            Outcome(CheckStatus.NOT_SUPPORTED, "guarded writer answers, allow-list has no writable entry")
        }
    }

    private fun checkSimCount(): Outcome<Pair<Int, Int>> {
        val slots: List<SimInfo> = simProvider.slots.value.filter { !it.slot.isDevice }.distinctBy { it.slot }
        if (slots.isEmpty()) return Outcome(CheckStatus.UNKNOWN, "no SIM slot reported")
        val present = slots.count { it.present }
        return Outcome(CheckStatus.SUPPORTED, "${slots.size} slots, $present present", slots.size to present)
    }

    private suspend fun checkModuleService(): Outcome<Unit> = when (sources.moduleServicePresent()) {
        true -> Outcome(CheckStatus.SUPPORTED, "boot module service present")
        false -> Outcome(CheckStatus.NOT_SUPPORTED, "boot module service not present")
        null -> Outcome(CheckStatus.UNKNOWN, "boot module answer not known")
    }

    private suspend fun checkHookHeartbeat(): Outcome<Unit> {
        val maxAgeMs = timing.hookHeartbeatMaxAge.inWholeMilliseconds
        return when (val beat = sources.hookHeartbeat()) {
            null -> Outcome(CheckStatus.UNKNOWN, "hook heartbeat answer not known")

            HookHeartbeat.Never -> Outcome(CheckStatus.NOT_SUPPORTED, "no hook heartbeat")

            is HookHeartbeat.Received -> {
                val ageS = beat.ageMs / MS_PER_S
                when {
                    beat.ageMs < 0 -> Outcome(CheckStatus.UNKNOWN, "hook heartbeat time is in the future")
                    beat.ageMs <= maxAgeMs -> Outcome(CheckStatus.SUPPORTED, "hook heartbeat $ageS s old")
                    else -> Outcome(CheckStatus.NOT_SUPPORTED, "hook heartbeat $ageS s old, stale")
                }
            }
        }
    }

    /**
     * Runs [block] for [check] within [timeout]. A timeout or an exception gives
     * [CheckStatus.UNKNOWN]. Cancellation of the caller is passed on.
     */
    private suspend fun <T> bounded(check: ProbeCheck, timeout: Duration, block: suspend () -> Outcome<T>): Checked<T> {
        val mark = timeSource.markNow()
        val outcome: Outcome<T> = try {
            withTimeoutOrNull(timeout) { block() } ?: Outcome(CheckStatus.UNKNOWN, "timed out after $timeout")
        } catch (e: TimeoutCancellationException) {
            currentCoroutineContext().ensureActive()
            Outcome(CheckStatus.UNKNOWN, "timed out inside the check")
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Outcome(CheckStatus.UNKNOWN, "failed (${Evidence.errorName(e)})")
        }
        val elapsed = mark.elapsedNow().inWholeMilliseconds.coerceAtLeast(0)
        val evidence = Evidence.cleanOr(outcome.evidence, "no evidence")
        // A value read before a status of unknown is still a value; the status decides use.
        return Checked(CheckResult(check, outcome.status, evidence, elapsed), outcome.value)
    }

    private class Outcome<out T>(val status: CheckStatus, val evidence: String, val value: T? = null)

    private class Checked<out T>(val result: CheckResult, val value: T?)

    /** Wraps a stat answer, so that a null answer (file absent) differs from a timeout. */
    private class StatAnswer(val value: NvStat?)

    private class QrtrResult(val found: List<Long>, val missing: List<Long>)

    private class RadioResult(val version: String?, val apis: Map<String, ApiResult>)

    private class Parts(
        val root: Checked<Unit>,
        val chipset: Checked<Pair<String?, String?>>,
        val qrtr: Checked<QrtrResult>,
        val diag: Checked<Unit>,
        val build: Checked<String>,
        val ota: Checked<OtaLogMode>,
        val qdb: Checked<QdbStatus>,
        val radio: Checked<RadioResult>,
        val oem: Checked<Unit>,
        val efsRead: Checked<Unit>,
        val efsWrite: Checked<Unit>,
        val sim: Checked<Pair<Int, Int>>,
        val l2: Checked<Unit>,
        val l3: Checked<Unit>,
    )

    companion object {
        /** The system property with the chipset maker. */
        const val PROP_SOC_MANUFACTURER: String = "ro.soc.manufacturer"

        /** The system property with the board platform. */
        const val PROP_BOARD_PLATFORM: String = "ro.board.platform"

        private const val MAX_U32: Long = 0xFFFF_FFFFL
        private const val MS_PER_S: Long = 1000L
    }
}
